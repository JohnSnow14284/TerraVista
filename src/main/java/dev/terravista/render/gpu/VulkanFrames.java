package dev.terravista.render.gpu;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.terravista.bootstrap.ModLog;
import dev.terravista.compat.IrisCompat;
import dev.terravista.config.ClientOptions;
import dev.terravista.mesh.MeshBuildQueue;
import dev.terravista.model.ModelBakingService;
import dev.terravista.render.AtlasReadback;
import dev.terravista.render.CameraProjection;
import dev.terravista.render.DepthConvention;
import dev.terravista.render.ReadbackStream;
import dev.terravista.render.UploadStream;
import dev.terravista.render.VisibleBoundsBuffer;
import dev.terravista.render.tree.RenderRadius;
import dev.terravista.render.tree.TreePipeline;
import dev.terravista.task.WeightedScheduler;
import dev.terravista.world.VoxelWorld;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import static org.lwjgl.vulkan.VK10.*;

/** 持有世界渲染资源，连接宿主帧入口与构造、退出生命周期。 */
public final class VulkanFrames {
    private final VoxelWorld world;
    private final FrameCommands commands;
    private final VulkanUploads uploads;
    private final VulkanReadbacks readbacks;
    private final DepthConvention convention;
    private final GpuModelTable modelTable;
    private final ModelBakingService models;
    private final MeshBuildQueue meshes;
    private final GpuGeometryTable geometry;
    private final TreePipeline tree;
    private final GpuVisibilityCleaner cleaner;
    private final LodTraversal traversal;
    private final TerrainDraws terrain;
    private final CompositePass composite;
    private final AmbientOcclusionPass occlusion;
    private final VisibleBoundsBuffer visible;
    private final BoundsPass bounds;
    private final VulkanViewTargets view;
    private final RenderRadius radius;
    private final FrameStages stages;
    private final IrisOpaqueRenderer irisOpaque;
    private final RenderHost defaultHost;
    public record IrisDrawStats(
            int geometryCount,
            int opaqueDrawCount,
            int temporalDrawCount,
            int translucentDrawCount,
            boolean hasReadbackCounts,
            boolean opaqueDepthPublished,
            boolean transDepthPublished) {}

    private int yieldedFrames;
    private boolean closed;
    private boolean lastOpaqueDepthPublished;
    private boolean lastTransDepthPublished;
    private Object2IntMap<BlockState> syncedCustomIds;
    private Object2IntMap<BlockState> lastCpuCustomIds;
    private Object2IntMap<BlockState> pendingGpuCustomIds;

    public VulkanFrames(VoxelWorld world, WeightedScheduler scheduler) {
        Deque<Runnable> cpu = new ArrayDeque<>();
        Deque<Runnable> gpu = new ArrayDeque<>();
        Deque<Runnable> singletons = new ArrayDeque<>();
        Runnable drain = null;
        world.acquireRef();
        try {
            ModLog.info("Render: Creating TerraVista pure-Vulkan render core");
            this.world = world;
            if (AdoptedDevice.current() == null) {
                throw new IllegalStateException("TerraVista Render: No Minecraft Vulkan host adapter registered");
            }
            commands = new FrameCommands(NativeRendererBackend.device());
            gpu.push(commands::close);
            drain = commands::waitIdleAndRetire;
            uploads = new VulkanUploads(commands, 1 << 26);
            gpu.push(uploads::free);
            readbacks = new VulkanReadbacks(commands, 1 << 25);
            gpu.push(readbacks::free);
            drain = readbacks::waitDiscard;
            UploadStream.register(uploads);
            singletons.push(UploadStream::clear);
            ReadbackStream.register(readbacks);
            singletons.push(ReadbackStream::clear);
            convention = DepthConvention.snapshot();
            AtlasReadback.register(new VulkanAtlasPixels(commands));
            singletons.push(AtlasReadback::clear);

            modelTable = new GpuModelTable(commands, uploads);
            gpu.push(modelTable::free);
            models = new ModelBakingService(world.palette(), modelTable);
            gpu.pop();
            gpu.push(models::shutdown);
            IrisCompat.applyMaterialIds(models.catalog::customIds);
            meshes = new MeshBuildQueue(world, models, scheduler, false);
            cpu.push(meshes::shutdown);
            geometry = new GpuGeometryTable(commands, 1 << 20, 2048L << 20);
            gpu.push(geometry::close);
            var nodeUpdates = new GpuNodeUpdates(commands, uploads);
            gpu.push(nodeUpdates::close);
            tree = new TreePipeline(1 << 21, geometry, meshes, nodeUpdates);
            gpu.pop();
            cpu.push(tree::stop);
            cleaner = new GpuVisibilityCleaner(commands, uploads, readbacks, tree);
            gpu.push(cleaner::close);
            traversal = new LodTraversal(commands, uploads, readbacks, convention, tree, cleaner, meshes);
            gpu.push(traversal::close);
            terrain = new TerrainDraws(commands, uploads, readbacks, convention, geometry, modelTable);
            gpu.push(terrain::close);
            composite = new CompositePass(commands, uploads, convention, ClientOptions.CONFIG.fog().hasFog);
            gpu.push(composite::close);
            occlusion = new AmbientOcclusionPass(commands, uploads, convention, ClientOptions.CONFIG.ssao());
            gpu.push(occlusion::close);
            visible = new VisibleBoundsBuffer(size -> new GpuBuffer(commands, size));
            gpu.push(visible::close);
            bounds = new BoundsPass(commands, uploads, convention);
            gpu.push(bounds::close);

            cpu.push(() -> {
                world.primaryListener(null);
                world.palette().onBiome(null);
            });
            world.primaryListener(tree::worldChanged);
            Arrays.stream(world.palette().biomeEntries()).forEach(models::addBiome);
            world.palette().onBiome(models::addBiome);
            tree.start();
            view = new VulkanViewTargets(commands, convention, geometry.maxSections());
            gpu.push(view::close);
            int minSection = Minecraft.getInstance().level.getMinSectionY() >> 5;
            int maxSection = (Minecraft.getInstance().level.getMaxSectionY() - 1) >> 5;
            radius = new RenderRadius(minSection, maxSection, tree::addRoot, tree::removeRoot);
            distance(ClientOptions.CONFIG.renderDistanceChunks(Minecraft.getInstance().options.getEffectiveRenderDistance()) / 32f);
            stages = new FrameStages(composite, bounds, visible, terrain, readbacks, tree, cleaner,
                    traversal, occlusion, uploads, radius, models);
            irisOpaque = new IrisOpaqueRenderer(commands, convention);
            gpu.push(irisOpaque::close);
            defaultHost = new VanillaVulkanHost(convention);
            commands.flushImmediate();
            ModLog.info("Render: TerraVista pure-Vulkan render core created with " + geometry.maxCapacity() + " geometry capacity");
        } catch (RuntimeException | Error failure) {
            rollback(cpu, failure);
            try {
                if (drain != null) drain.run();
            } catch (RuntimeException | Error cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            rollback(gpu, failure);
            rollback(singletons, failure);
            world.releaseRef();
            throw failure;
        }
    }

    private static void rollback(Deque<Runnable> actions, Throwable failure) {
        while (!actions.isEmpty()) {
            try {
                actions.pop().run();
            } catch (RuntimeException | Error cleanupFailure) {
                if (cleanupFailure != failure) failure.addSuppressed(cleanupFailure);
            }
        }
    }

    /** 更新相机与附件，并在宿主命令缓冲内执行本帧。 */
    public void record(RenderTarget target, MinecraftDeviceAdapter adapter, ChunkRenderMatrices matrices,
                       double x, double y, double z) {
        record(defaultHost, target, adapter, matrices, x, y, z);
    }

    /** 通过指定宿主获取附件布局并在宿主命令缓冲内执行本帧。 */
    public void record(RenderHost host, RenderTarget target, MinecraftDeviceAdapter adapter,
                       ChunkRenderMatrices matrices, double x, double y, double z) {
        var activeConvention = host.depthConvention();
        if (!activeConvention.equals(convention)) {
            ModLog.warn("Render: Host depth convention mismatch (" + activeConvention
                    + " != " + convention + "), skipping frame");
            return;
        }
        yieldedFrames = 0;
        var frameCommand = adapter.frameCommandBuffer();
        if (frameCommand == null) {
            ModLog.warn("Render: TerraVista VK: no frame command buffer at hook point, skipping frame");
            return;
        }
        var camera = Minecraft.getInstance().gameRenderer.gameRenderState().levelRenderState.cameraRenderState;
        if (camera == null || !camera.initialized) return;
        var frame = host.attachments(view, target);
        if (frame.width() <= 0 || frame.height() <= 0) return;
        distance(ClientOptions.CONFIG.renderDistanceChunks(Minecraft.getInstance().options.getEffectiveRenderDistance()) / 32f);
        commands.flushImmediate();
        commands.beginFrame(frameCommand);
        try {
            var projection = CameraProjection.extend(activeConvention, matrices.projection());
            var fog = camera.fogData == null ? null : new FogParameters(
                    camera.fogData.color.x, camera.fogData.color.y, camera.fogData.color.z, camera.fogData.color.w,
                    camera.fogData.environmentalStart, camera.fogData.environmentalEnd,
                    camera.fogData.renderDistanceStart, camera.fogData.renderDistanceEnd);
            view.state.sourceProjection(matrices.projection()).projection(projection)
                    .modelView(matrices.modelView()).camera(x, y, z).size(frame.width(), frame.height())
                    .fog(fog).refresh();
            view.state.frame++;
            view.ensureTargets();
            view.attachments.markUsed(commands.retirement().currentFrame());
            stages.record(frame);
            readbacks.tick();
        } finally {
            commands.endFrame();
            commands.retirement().poll();
        }
    }

    /** 在 Iris deferred 之前录制 TV 不透明地形至指定 MRT 附件并导出深度。 */
    public boolean recordIrisOpaque(
            long pipelineGeneration,
            GpuTextureView[] colorTargets,
            GpuTextureView vanillaDepth,
            GpuTextureView vxOpaqueDepth,
            GpuTextureView vxTransDepth,
            String opaqueGlslSource,
            MinecraftDeviceAdapter adapter,
            ChunkRenderMatrices matrices,
            double x,
            double y,
            double z) {
        if (closed || colorTargets == null || colorTargets.length == 0 || vanillaDepth == null) return false;
        var frameCommand = adapter.frameCommandBuffer();
        if (frameCommand == null) return false;
        var camera = Minecraft.getInstance().gameRenderer.gameRenderState().levelRenderState.cameraRenderState;
        if (camera == null || !camera.initialized) return false;
        int width = vanillaDepth.texture().getWidth(0);
        int height = vanillaDepth.texture().getHeight(0);
        if (width <= 0 || height <= 0) return false;

        yieldedFrames = 0;
        distance(ClientOptions.CONFIG.renderDistanceChunks(Minecraft.getInstance().options.getEffectiveRenderDistance()) / 32f);
        commands.flushImmediate();
        commands.beginFrame(frameCommand);
        try {
            var projection = CameraProjection.extend(convention, matrices.projection());
            var fog = camera.fogData == null ? null : new FogParameters(
                    camera.fogData.color.x, camera.fogData.color.y, camera.fogData.color.z, camera.fogData.color.w,
                    camera.fogData.environmentalStart, camera.fogData.environmentalEnd,
                    camera.fogData.renderDistanceStart, camera.fogData.renderDistanceEnd);
            view.state.sourceProjection(matrices.projection()).projection(projection)
                    .modelView(matrices.modelView()).camera(x, y, z).size(width, height)
                    .fog(fog).refresh();
            view.state.frame++;
            view.ensureTargets();
            view.attachments.markUsed(commands.retirement().currentFrame());

            var frame = new FrameAttachments(
                    view, colorTargets[0], vanillaDepth, width, height,
                    VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL);
            composite.initialize(frame);
            syncMaterialIdsOnGpu();
            bounds.record(view, visible);
            terrain.publish(view);
            var pipeline = irisOpaque.ensureOpaquePipeline(pipelineGeneration, view, colorTargets, opaqueGlslSource);
            terrain.opaqueInto(view, colorTargets, pipeline, irisOpaque.extraUniforms());
            DepthSetupPass.sampled(view);
            view.depthPyramid.build(view.attachments.depthSampleView, view.state.width, view.state.height);
            DepthSetupPass.attachment(view);
            readbacks.tick();
            tree.tick(traversal.nodes(), cleaner);
            cleaner.processFrame(traversal.nodes());
            traversal.record(view);
            terrain.build(view);
            terrain.temporalInto(view, colorTargets, pipeline, irisOpaque.extraUniforms());
            DepthSetupPass.sampled(view);
            lastOpaqueDepthPublished = vxOpaqueDepth != null;
            if (vxOpaqueDepth != null) irisOpaque.exportDepth(view, vxOpaqueDepth);
            if (vxTransDepth != null) {
                irisOpaque.exportDepth(view, vxTransDepth);
                lastTransDepthPublished = true;
            } else {
                lastTransDepthPublished = false;
            }
            commands.barrier(
                    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                    VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_READ_BIT);
            stages.finishCpuFrame(view);
            readbacks.tick();
            return true;
        } catch (RuntimeException failure) {
            ModLog.error("Render: Iris Voxy opaque pass failed; yielding LOD for current pipeline", failure);
            return false;
        } finally {
            commands.endFrame();
            commands.retirement().poll();
        }
    }

    /** 在 Iris deferred 之前、不透明 LOD 录制之后录制 TV 半透明地形至指定 MRT 附件并更新半透明深度。 */
    public boolean recordIrisTranslucent(
            IrisOpaqueRenderer.TranslucentFrame frame,
            GpuTextureView vxTransDepth,
            MinecraftDeviceAdapter adapter) {
        if (closed || frame == null || frame.colorTargets() == null || frame.colorTargets().length == 0) return false;
        if (view.attachments.depthStencil == null || view.state.width <= 0 || view.state.height <= 0) return false;
        var frameCommand = adapter.frameCommandBuffer();
        if (frameCommand == null) return false;

        commands.beginFrame(frameCommand);
        try {
            DepthSetupPass.attachment(view);
            var pipeline = irisOpaque.ensureTranslucentPipeline(view, frame);
            terrain.translucentInto(view, irisOpaque, frame, pipeline);
            DepthSetupPass.sampled(view);
            if (vxTransDepth != null) {
                irisOpaque.exportDepth(view, vxTransDepth);
                lastTransDepthPublished = true;
            }
            commands.barrier(
                    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                    VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
                            | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                    VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
            return true;
        } catch (RuntimeException failure) {
            ModLog.error("Render: Iris Voxy translucent pass failed; skipping translucent LODs for current pipeline", failure);
            return false;
        } finally {
            commands.endFrame();
            commands.retirement().poll();
        }
    }

    /** 仅导出当前 TV 内部深度至指定目标，用于半透明阶段跳过或失败时的安全兜底。 */
    public boolean exportIrisDepth(GpuTextureView dstDepth, MinecraftDeviceAdapter adapter) {
        if (closed || dstDepth == null || adapter == null) return false;
        if (view.attachments.depthStencil == null || view.state.width <= 0 || view.state.height <= 0) return false;
        var frameCommand = adapter.frameCommandBuffer();
        if (frameCommand == null) return false;
        commands.beginFrame(frameCommand);
        try {
            DepthSetupPass.sampled(view);
            irisOpaque.exportDepth(view, dstDepth);
            lastTransDepthPublished = true;
            commands.barrier(
                    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                    VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_READ_BIT);
            return true;
        } catch (RuntimeException failure) {
            ModLog.error("Render: Iris Voxy depth fallback export failed", failure);
            return false;
        } finally {
            commands.endFrame();
            commands.retirement().poll();
        }
    }

    /** 停绘期间排空在途回读与延迟释放任务，并在持续停绘后回收瞬态屏幕附件。 */
    public void tickYielded() {
        if (closed) return;
        if (yieldedFrames < 120) {
            yieldedFrames++;
            if (yieldedFrames == 120) {
                view.releaseTransientAttachments();
            }
        }
        commands.retirement().poll();
        readbacks.tick();
    }

    public void applyMaterialIdsCpu() {
        if (closed) return;
        IrisCompat.applyMaterialIds(this::syncMaterialIds);
    }

    public void syncMaterialIds(Object2IntMap<BlockState> mapping) {
        if (closed || mapping == null) return;
        if (mapping != lastCpuCustomIds) {
            lastCpuCustomIds = mapping;
            models.catalog.customIds(mapping);
        }
        pendingGpuCustomIds = mapping;
    }

    private void syncMaterialIdsOnGpu() {
        Object2IntMap<BlockState> mapping = pendingGpuCustomIds;
        if (mapping != null) {
            applyCustomIdsToGpu(mapping);
            return;
        }
        IrisCompat.applyMaterialIds(this::applyCustomIdsToGpu);
    }

    private void applyCustomIdsToGpu(Object2IntMap<BlockState> mapping) {
        if (mapping == null || mapping == syncedCustomIds) return;
        syncedCustomIds = mapping;
        int patched = models.catalog.syncCustomIds(mapping, modelTable::updateCustomId);
        if (patched > 0) {
            uploads.commit();
        }
        int waterId = mapping.getOrDefault(Blocks.WATER.defaultBlockState(), 0);
        ModLog.info("Compat: Synced Iris material IDs (mapSize=" + mapping.size()
                + ", patchedModels=" + patched + ", waterId=" + waterId + ")");
    }

    public boolean hasRecordedFrame() {
        return !closed && view != null && view.state.frame > 0;
    }

    public IrisDrawStats irisDrawStats() {
        return new IrisDrawStats(
                terrain.geometryCount(),
                terrain.lastOpaqueCount(),
                terrain.lastTemporalCount(),
                terrain.lastTranslucentCount(),
                terrain.hasReadbackCounts(),
                lastOpaqueDepthPublished,
                lastTransDepthPublished);
    }

    public void distance(float sections) { radius.radius((int) Math.ceil(sections + 1)); }

    public void debug(List<String> lines) {
        lines.add("TerraVista Vulkan host: " + NativeRendererBackend.status());
        lines.add("TerraVista Iris: " + IrisCompat.debugStatus());
        lines.add("TerraVista GPU buffers [count/MB]: [" + GpuBuffer.count() + "/" + (GpuBuffer.totalBytes() / 1_000_000) + "]");
        models.addDebugData(lines);
        meshes.addDebugData(lines);
        tree.addDebug(lines);
        occlusion.debug(lines);
    }

    /** 先停止生产者，再按宿主设备存活状态释放渲染资源。 */
    public void close() {
        if (closed) return;
        closed = true;
        ModLog.info("Render: Shutting down TerraVista pure-Vulkan render core");
        try {
            world.primaryListener(null);
            world.palette().onBiome(null);
            world.palette().onBlock(null);
            tree.stop();
            meshes.shutdown();
        } catch (Exception failure) {
            ModLog.error("Render: Error stopping VK render core CPU services", failure);
        }
        if (AdoptedDevice.current() != null) {
            try {
                readbacks.waitDiscard();
                cleanup("model service", models::shutdown);
                cleanup("bound renderer", bounds::close);
                cleanup("visible section stream", visible::close);
                cleanup("traversal", traversal::close);
                cleanup("node cleaner", cleaner::close);
                cleanup("geometry data", geometry::close);
                cleanup("terrain renderer", terrain::close);
                cleanup("SSAO", occlusion::close);
                cleanup("compositor", composite::close);
                cleanup("iris opaque renderer", irisOpaque::close);
                cleanup("view targets", view::close);
                cleanup("upload stream", uploads::free);
                cleanup("download stream", readbacks::free);
                cleanup("frame context", commands::close);
            } catch (Exception failure) {
                ModLog.error("Render: Error shutting down VK render core GPU resources", failure);
            }
        } else {
            ModLog.warn("Render: TerraVista VK: Minecraft's Vulkan device is already gone at shutdown; "
                    + "skipping GPU teardown to avoid destroying objects on a dead device");
        }
        UploadStream.clear();
        ReadbackStream.clear();
        AtlasReadback.clear();
        world.releaseRef();
        ModLog.info("Render: Vulkan renderer shutdown complete");
    }

    private static void cleanup(String name, Runnable action) {
        try {
            action.run();
        } catch (Exception failure) {
            ModLog.error("Render: Error shutting down VK render core component: " + name, failure);
        }
    }

    public VisibleBoundsBuffer visibleBounds() { return visible; }
    public VoxelWorld world() { return world; }
}
