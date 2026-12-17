package dev.terravista.compat.iris;

import com.google.common.collect.ImmutableSet;
import dev.terravista.bootstrap.ModLog;
import dev.terravista.compat.IrisCompat;
import dev.terravista.compat.RenderSessionAccess;
import dev.terravista.config.ClientOptions;
import dev.terravista.render.CameraProjection;
import dev.terravista.render.DepthConvention;
import dev.terravista.render.GraphicsMode;
import dev.terravista.render.TerrainPassBridge;
import dev.terravista.render.gpu.AdoptedDevice;
import dev.terravista.render.gpu.IrisOpaqueRenderer;
import dev.terravista.render.gpu.MinecraftDeviceAdapter;
import dev.terravista.render.gpu.MinecraftFrameAccess;
import dev.terravista.render.gpu.StagedFrameContext;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import net.irisshaders.iris.compat.dh.DHCompat;
import net.irisshaders.iris.gl.buffer.ShaderStorageBufferHolder;
import net.irisshaders.iris.pipeline.CustomTextureManager;
import net.irisshaders.iris.shaderpack.include.AbsolutePackPath;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import net.irisshaders.iris.shaderpack.programs.ProgramSet;
import net.irisshaders.iris.targets.RenderTarget;
import net.irisshaders.iris.targets.RenderTargets;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.irisshaders.iris.uniforms.buffer.FrameUniforms;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.block.state.BlockState;

/** 管理每个 Iris 管线实例的上下文、VOXY=3 宏与单次回退、占位深度及观测日志。 */
public final class IrisBridgeHost {
    private static final AtomicLong GENERATION = new AtomicLong();
    private static final Map<RenderTargets, IrisPipelineContext> CONTEXTS_BY_TARGETS = new IdentityHashMap<>();
    private static final String[] VOXY_SEARCH_DIRS = {"", "world0", "world-1", "world1", "dimensions"};

    private static IrisPipelineContext currentContext;
    private static Path currentPackPath;
    private static boolean voxyMacroInjected;
    private static boolean voxyMacroSuppressed;
    private static boolean fallbackInProgress;

    public static VoxyPatchSpec.ParseResult inspectProgramSet(
            AbsolutePackPath directory, Function<AbsolutePackPath, String> sourceProvider) {
        String dirPath = directory.getPathString();
        String rawJson;
        String opaqueGlsl;
        String translucentGlsl;
        try {
            rawJson = sourceProvider.apply(directory.resolve("voxy.json"));
            opaqueGlsl = sourceProvider.apply(directory.resolve("voxy_opaque.glsl"));
            translucentGlsl = sourceProvider.apply(directory.resolve("voxy_translucent.glsl"));
        } catch (RuntimeException failure) {
            ModLog.warn("Compat: Iris source provider threw while inspecting " + dirPath, failure);
            return VoxyPatchSpec.ParseResult.invalid(dirPath, "sourceProvider failed: " + failure.getMessage());
        }
        var result = VoxyPatchSpec.parse(dirPath, rawJson, opaqueGlsl, translucentGlsl);
        if (result.present()) {
            if (result.valid()) {
                ModLog.info("Compat: Iris Voxy manifest [" + result.manifestSummary() + "]");
            } else {
                ModLog.warn("Compat: Iris Voxy manifest invalid [" + result.manifestSummary() + "]");
            }
        } else {
            ModLog.info("Compat: Iris Voxy manifest [" + result.manifestSummary() + "]");
        }
        return result;
    }

    public static synchronized boolean shouldInjectVoxyMacro(Path shaderPackPath) {
        if (!Objects.equals(currentPackPath, shaderPackPath)) {
            currentPackPath = shaderPackPath;
            voxyMacroSuppressed = false;
        }
        if (voxyMacroSuppressed || fallbackInProgress) return false;
        if (!GraphicsMode.nativeVulkan() || DHCompat.hasRenderingEnabled()) return false;
        return hasVoxyJson(shaderPackPath);
    }

    public static synchronized void markVoxyMacroInjected(boolean injected) {
        voxyMacroInjected = injected;
    }

    public static synchronized boolean wasVoxyMacroInjected() {
        return voxyMacroInjected;
    }

    public static synchronized boolean canFallbackRetry() {
        return voxyMacroInjected && !fallbackInProgress && !voxyMacroSuppressed;
    }

    public static synchronized void beginFallbackRetry() {
        fallbackInProgress = true;
        voxyMacroSuppressed = true;
        voxyMacroInjected = false;
    }

    public static synchronized void endFallbackRetry() {
        fallbackInProgress = false;
    }

    /** 仅用于测试重置与状态验证。 */
    static synchronized void resetMacroFallbackForTest() {
        currentPackPath = null;
        voxyMacroInjected = false;
        voxyMacroSuppressed = false;
        fallbackInProgress = false;
    }

    private static boolean hasVoxyJson(Path shaderPackRoot) {
        if (shaderPackRoot == null) return false;
        for (String sub : VOXY_SEARCH_DIRS) {
            Path candidate = sub.isEmpty()
                    ? shaderPackRoot.resolve("voxy.json")
                    : shaderPackRoot.resolve(sub).resolve("voxy.json");
            if (Files.isRegularFile(candidate)) return true;
        }
        return false;
    }

    public static IrisPipelineContext onPipelineCreated(
            ProgramSet programSet,
            RenderTargets targets,
            ImmutableSet<Integer> flippedAfterPrepare,
            ImmutableSet<Integer> flippedAfterTranslucent,
            boolean dhActive) {
        long gen = GENERATION.incrementAndGet();
        var patch = programSet instanceof ProgramSetPatchAccess access ? access.terravista$voxyPatch() : null;
        String dir = programSet instanceof ProgramSetPatchAccess access ? access.terravista$packDirectory() : "?";
        var ctx = new IrisPipelineContext(
                gen, programSet, patch, dhActive, voxyMacroInjected,
                targets, flippedAfterPrepare, flippedAfterTranslucent);
        synchronized (IrisBridgeHost.class) {
            currentContext = ctx;
            if (targets != null) {
                CONTEXTS_BY_TARGETS.put(targets, ctx);
            }
        }
        ctx.ensurePlaceholderDepth(targets);
        int targetCount = targets != null ? targets.getRenderTargetCount() : 0;
        String patchState = patch == null ? "uninspected"
                : (patch.valid() ? "valid" : (patch.present() ? "invalid" : "absent"));
        boolean canBridge = canBridge(ctx);
        IrisCompat.setBridgeActive(canBridge);
        ModLog.info("Compat: Iris pipeline created (gen=" + gen + ", dir=" + dir
                + ", voxy=" + patchState + ", voxyMacro=" + voxyMacroInjected
                + ", bridgeActive=" + canBridge
                + ", targets=" + targetCount + ", dhActive=" + dhActive
                + ", flippedPrepare=" + flippedAfterPrepare
                + ", flippedTranslucent=" + flippedAfterTranslucent + ")");
        return ctx;
    }

    private static boolean canBridge(IrisPipelineContext ctx) {
        if (ctx == null || ctx.dhActive() || !ctx.voxyMacroActive() || ctx.opaqueBridgeFailed()) return false;
        var patch = ctx.patch();
        if (patch == null || !patch.valid() || !patch.spec().opaqueStageReady()) return false;
        return supportsManifestCapabilities(ctx, patch.spec());
    }

    private static boolean supportsManifestCapabilities(IrisPipelineContext ctx, VoxyPatchSpec.Spec spec) {
        boolean badScale = spec.hasRenderScale()
                && (Math.abs(spec.renderScaleX() - 1.0f) > 1e-3f || Math.abs(spec.renderScaleY() - 1.0f) > 1e-3f);
        if (badScale || spec.hasTaaOffset()) {
            if (!ctx.capabilityWarningLogged()) {
                ctx.markCapabilityWarningLogged();
                ModLog.warn("Compat: Iris Voxy manifest requests unsupported renderScale=["
                        + spec.renderScaleX() + "," + spec.renderScaleY()
                        + "] or taaOffset=" + spec.hasTaaOffset() + "; yielding LOD bridge");
            }
            return false;
        }
        return true;
    }

    public static void onBeginLevelRendering(IrisPipelineContext ctx, RenderTargets targets) {
        if (ctx == null || targets == null) return;
        synchronized (IrisBridgeHost.class) {
            if (currentContext != ctx) {
                IrisVoxyUniforms.reset();
                currentContext = ctx;
            }
            if (CONTEXTS_BY_TARGETS.get(targets) != ctx) {
                CONTEXTS_BY_TARGETS.put(targets, ctx);
            }
        }
        boolean bridge = canBridge(ctx);
        IrisCompat.setBridgeActive(bridge);
        if (bridge) {
            var session = RenderSessionAccess.current();
            if (session != null && session.hasFrameResources()) {
                session.syncMaterialIds(currentBlockStateIds());
            }
        }
        ctx.ensurePlaceholderDepth(targets);
        long token = ctx.nextBeginFrameId();
        var depthParams = IrisDepthParameters.current();
        var rawDeviceProj = CameraProjection.currentDeviceProjection();
        if (rawDeviceProj == null && TerrainPassBridge.hasCapturedFrame() && TerrainPassBridge.capturedMatrices() != null) {
            rawDeviceProj = TerrainPassBridge.capturedMatrices().projection();
        }
        var vxProj = rawDeviceProj != null
                ? CameraProjection.toIrisProjection(
                        depthParams.deviceConvention(),
                        CameraProjection.extend(depthParams.deviceConvention(), rawDeviceProj))
                : null;
        int distance = ClientOptions.CONFIG.renderDistanceChunks(
                Minecraft.getInstance().options.getEffectiveRenderDistance());
        IrisVoxyUniforms.updateFrameForStep(
                token,
                CapturedRenderingState.INSTANCE.getGbufferModelView(),
                vxProj,
                distance,
                depthParams.nearPlane(),
                depthParams.farPlane());
    }

    public static void onBeforeDeferred(
            IrisPipelineContext ctx,
            RenderTargets targets,
            ImmutableSet<Integer> flippedAfterPrepare,
            FrameUniforms frameUniforms,
            ShaderStorageBufferHolder ssboHolder,
            CustomTextureManager customTextureManager) {
        if (ctx == null || targets == null) return;
        synchronized (IrisBridgeHost.class) {
            if (currentContext != ctx) {
                IrisVoxyUniforms.reset();
                currentContext = ctx;
            }
            if (CONTEXTS_BY_TARGETS.get(targets) != ctx) {
                CONTEXTS_BY_TARGETS.put(targets, ctx);
            }
        }
        if (ctx.stagedFrame().isOpen()) {
            ctx.stagedFrame().cancel();
        }
        if (ctx.lastBeginFrameId() == 0L || ctx.needsDepthRefresh(targets)) {
            ctx.ensurePlaceholderDepth(targets);
        }

        if (ctx.lastBeginFrameId() == 0L) {
            var mc = Minecraft.getInstance();
            int distance = ClientOptions.CONFIG.renderDistanceChunks(mc.options.getEffectiveRenderDistance());
            var depthParams = IrisDepthParameters.current();
            var capturedMatrices = TerrainPassBridge.capturedMatrices();
            var rawDeviceProj = capturedMatrices != null
                    ? capturedMatrices.projection()
                    : CameraProjection.currentDeviceProjection();
            var vxProj = rawDeviceProj != null
                    ? CameraProjection.toIrisProjection(
                            depthParams.deviceConvention(),
                            CameraProjection.extend(depthParams.deviceConvention(), rawDeviceProj))
                    : null;
            IrisVoxyUniforms.updateFrameForStep(
                    Long.MIN_VALUE,
                    capturedMatrices != null ? capturedMatrices.modelView() : CapturedRenderingState.INSTANCE.getGbufferModelView(),
                    vxProj,
                    distance,
                    depthParams.nearPlane(),
                    depthParams.farPlane());
        }

        var depth = targets.getDepthTexture();
        int width = depth != null ? depth.getWidth(0) : 0;
        int height = depth != null ? depth.getHeight(0) : 0;
        String dim = currentDimension();
        long frame = ctx.nextFrameIndex();
        ctx.recordBeforeDeferredHit();
        ctx.stagedFrame().begin(ctx.generation(), frame, dim, width, height);

        boolean deferTransDepth = shouldDeferTransDepthExport(ctx);
        boolean recorded = tryRecordOpaque(ctx, targets, flippedAfterPrepare, deferTransDepth);
        if (recorded) {
            ctx.recordOpaqueRecordedHit();
            ctx.stagedFrame().markOpaqueRecorded(ctx.generation());
            boolean transOk = tryRecordTranslucent(
                    ctx, targets, flippedAfterPrepare, frameUniforms, ssboHolder, customTextureManager);
            if (transOk) {
                ctx.recordTranslucentRecordedHit();
                ctx.recordDepthExport();
            } else if (deferTransDepth) {
                var session = RenderSessionAccess.current();
                boolean fallbackOk = session != null
                        && session.hasFrameResources()
                        && AdoptedDevice.current() instanceof MinecraftDeviceAdapter adapter
                        && session.exportIrisDepth(ctx.transDepthView(targets), adapter);
                if (fallbackOk) {
                    ctx.recordDepthExport();
                } else {
                    ctx.markPlaceholderDepthDirty();
                    ctx.clearPlaceholderDepthIfDirty();
                }
            }
        } else {
            ctx.clearPlaceholderDepthIfDirty();
            ctx.stagedFrame().markOpaqueObserved(ctx.generation());
        }

        if (ctx.shouldLogTelemetry(dim, width, height, recorded, frame)) {
            logStageTargets("beforeDeferred", ctx, frame, dim, targets, flippedAfterPrepare);
        }
    }

    private static boolean canAttemptTranslucent(IrisPipelineContext ctx) {
        if (ctx == null || ctx.dhActive() || !ctx.voxyMacroActive() || ctx.translucentBridgeFailed()) return false;
        var patch = ctx.patch();
        return patch != null && patch.valid() && patch.spec().translucentStageReady();
    }

    private static boolean shouldDeferTransDepthExport(IrisPipelineContext ctx) {
        return canAttemptTranslucent(ctx)
                && !ctx.patch().spec().samplers().contains("vxDepthTexTrans");
    }

    private static boolean tryRecordOpaque(
            IrisPipelineContext ctx,
            RenderTargets targets,
            ImmutableSet<Integer> flippedAfterPrepare,
            boolean deferTransDepth) {
        if (!canBridge(ctx)) return false;
        var patch = ctx.patch();
        if (!GraphicsMode.nativeVulkan() || !TerrainPassBridge.hasCapturedFrame()) return false;
        if (!(AdoptedDevice.current() instanceof MinecraftDeviceAdapter adapter)) return false;
        var session = RenderSessionAccess.current();
        if (session == null || !session.hasFrameResources()) return false;

        var buffers = patch.spec().opaqueDrawBuffers();
        var colorTargets = ctx.opaqueColorTargets(buffers.size());
        for (int i = 0; i < buffers.size(); i++) {
            int idx = buffers.get(i);
            RenderTarget rt = idx < targets.getRenderTargetCount() ? targets.getOrCreate(idx) : null;
            if (rt == null) return false;
            boolean alt = flippedAfterPrepare != null && flippedAfterPrepare.contains(idx);
            colorTargets[i] = rt.getTextureView(alt, false);
            if (colorTargets[i] == null) return false;
        }

        var origin = TerrainPassBridge.capturedOrigin();
        var matrices = TerrainPassBridge.capturedMatrices();
        var vanillaDepth = targets.getDepthTextureView(1);
        var vxOpaqueDepth = ctx.opaqueDepthView(targets);
        var vxTransDepth = deferTransDepth ? null : ctx.transDepthView(targets);
        ctx.markPlaceholderDepthDirty();
        boolean ok = session.recordIrisOpaque(
                ctx.generation(),
                colorTargets,
                vanillaDepth,
                vxOpaqueDepth,
                vxTransDepth,
                patch.spec().opaqueGlslSource(),
                adapter,
                matrices,
                origin.x,
                origin.y,
                origin.z);
        if (ok) {
            if (vxOpaqueDepth != null) ctx.recordDepthExport();
            if (vxTransDepth != null) ctx.recordDepthExport();
        } else {
            ctx.markOpaqueBridgeFailed();
            IrisCompat.setBridgeActive(false);
        }
        return ok;
    }

    public static void onAfterDeferred(IrisPipelineContext ctx, RenderTargets targets) {
        if (ctx == null || targets == null) return;
        ctx.recordAfterDeferredHit();
        var phase = ctx.stagedFrame().phase();
        if ((phase == StagedFrameContext.Phase.OPAQUE_OBSERVED || phase == StagedFrameContext.Phase.OPAQUE_RECORDED)
                && ctx.stagedFrame().hostGeneration() == ctx.generation()) {
            ctx.stagedFrame().markTranslucentObserved(ctx.generation());
        }
    }

    private static boolean tryRecordTranslucent(
            IrisPipelineContext ctx,
            RenderTargets targets,
            ImmutableSet<Integer> flippedAfterPrepare,
            FrameUniforms frameUniforms,
            ShaderStorageBufferHolder ssboHolder,
            CustomTextureManager customTextureManager) {
        if (!canAttemptTranslucent(ctx)) return false;
        var patch = ctx.patch();
        if (!GraphicsMode.nativeVulkan() || !TerrainPassBridge.hasCapturedFrame()) return false;
        if (!(AdoptedDevice.current() instanceof MinecraftDeviceAdapter adapter)) return false;
        var session = RenderSessionAccess.current();
        if (session == null || !session.hasFrameResources()) return false;

        var buffers = patch.spec().translucentDrawBuffers();
        var colorTargets = ctx.translucentColorTargets(buffers.size());
        var blends = ctx.translucentBlends();
        for (int i = 0; i < buffers.size(); i++) {
            int idx = buffers.get(i);
            RenderTarget rt = idx < targets.getRenderTargetCount() ? targets.getOrCreate(idx) : null;
            if (rt == null) return false;
            boolean alt = flippedAfterPrepare != null && flippedAfterPrepare.contains(idx);
            colorTargets[i] = rt.getTextureView(alt, false);
            if (colorTargets[i] == null) return false;
        }

        List<IrisOpaqueRenderer.UniformField> frameFields = ctx.frameUniformFields(frameUniforms);
        long uniformBuf = 0L, uniformOff = 0L, uniformSize = 0L;
        if (frameUniforms != null && !frameFields.isEmpty()) {
            var slice = frameUniforms.snapshot();
            uniformBuf = MinecraftFrameAccess.buffer(slice.buffer());
            uniformOff = slice.offset();
            uniformSize = slice.length();
        }

        List<IrisOpaqueRenderer.SsboBinding> ssbos = ctx.reusableSsbos();
        ssbos.clear();
        if (ssboHolder != null) {
            for (var entry : patch.spec().ssbos().entrySet()) {
                var ssbo = ssboHolder.getBuffer(entry.getKey());
                var slice = ssbo.slice();
                ssbos.add(new IrisOpaqueRenderer.SsboBinding(
                        entry.getKey(),
                        entry.getValue(),
                        MinecraftFrameAccess.buffer(slice.buffer()),
                        slice.offset(),
                        slice.length()));
            }
        }

        List<IrisOpaqueRenderer.SamplerBinding> samplers = ctx.reusableSamplers();
        samplers.clear();
        for (String name : patch.spec().samplers()) {
            var resolved = resolveSampler(name, ctx, targets, flippedAfterPrepare, customTextureManager);
            if (resolved == null) {
                ModLog.warn("Compat: Missing Iris sampler '" + name + "' for translucent Voxy pass");
                ctx.markTranslucentBridgeFailed();
                return false;
            }
            samplers.add(resolved);
        }

        var frame = new IrisOpaqueRenderer.TranslucentFrame(
                ctx.generation(),
                ctx.translucentLayoutHash(frameFields),
                colorTargets,
                blends,
                patch.spec().translucentGlslSource(),
                ctx.requestedUniforms(),
                frameFields,
                uniformBuf,
                uniformOff,
                uniformSize,
                ssbos,
                samplers);
        boolean ok = session.recordIrisTranslucent(frame, ctx.transDepthView(targets), adapter);
        if (!ok) {
            ctx.markTranslucentBridgeFailed();
        }
        return ok;
    }

    private static IrisOpaqueRenderer.SamplerBinding resolveSampler(
            String name,
            IrisPipelineContext ctx,
            RenderTargets targets,
            ImmutableSet<Integer> flipped,
            CustomTextureManager customTextureManager) {
        com.mojang.renderpearl.api.textures.GpuTextureView view = null;
        boolean linear = false;
        boolean repeat = false;
        switch (name) {
            case "vxDepthTexOpaque" -> view = ctx.opaqueDepthView(targets);
            case "vxDepthTexTrans" -> view = ctx.transDepthView(targets);
            case "depthtex0" -> view = targets.getDepthTextureView(0);
            case "depthtex1" -> view = targets.getDepthTextureView(1);
            case "depthtex2" -> view = targets.getDepthTextureView(2);
            case "noisetex" -> {
                if (customTextureManager != null && customTextureManager.getNoiseTexture() != null) {
                    view = customTextureManager.getNoiseTexture().getTextureView();
                    linear = true;
                    repeat = true;
                }
            }
            default -> {
                if (name.startsWith("colortex")) {
                    try {
                        int idx = Integer.parseInt(name.substring("colortex".length()));
                        if (idx >= 0 && idx < targets.getRenderTargetCount()) {
                            RenderTarget rt = targets.getOrCreate(idx);
                            if (rt != null) {
                                boolean alt = flipped != null && flipped.contains(idx);
                                view = rt.getTextureView(alt, false);
                                linear = true;
                            }
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        return view == null ? null : new IrisOpaqueRenderer.SamplerBinding(
                name, MinecraftFrameAccess.view(view), linear, repeat);
    }

    public static void onBeforeComposite(IrisPipelineContext ctx) {
        if (ctx == null) return;
        ctx.recordBeforeCompositeHit();
        if (ctx.stagedFrame().isOpen() && ctx.stagedFrame().hostGeneration() == ctx.generation()) {
            ctx.stagedFrame().finish(ctx.generation());
        }
    }

    public static void onPipelineDestroyed(IrisPipelineContext ctx) {
        if (ctx == null) return;
        synchronized (IrisBridgeHost.class) {
            if (ctx.renderTargets() != null) {
                CONTEXTS_BY_TARGETS.remove(ctx.renderTargets(), ctx);
            }
            if (currentContext == ctx) {
                currentContext = null;
                IrisCompat.setBridgeActive(false);
                IrisVoxyUniforms.reset();
            }
        }
        ctx.close();
    }

    public static com.mojang.renderpearl.api.textures.GpuTextureView currentOpaqueDepthView(RenderTargets targets) {
        IrisPipelineContext ctx;
        synchronized (IrisBridgeHost.class) {
            ctx = targets != null ? CONTEXTS_BY_TARGETS.get(targets) : null;
            if (ctx == null) ctx = currentContext;
        }
        if (ctx != null) return ctx.opaqueDepthView(targets);
        return targets != null ? targets.getDepthTextureView(1) : null;
    }

    public static com.mojang.renderpearl.api.textures.GpuTextureView currentTransDepthView(RenderTargets targets) {
        IrisPipelineContext ctx;
        synchronized (IrisBridgeHost.class) {
            ctx = targets != null ? CONTEXTS_BY_TARGETS.get(targets) : null;
            if (ctx == null) ctx = currentContext;
        }
        if (ctx != null) return ctx.transDepthView(targets);
        return targets != null ? targets.getDepthTextureView(1) : null;
    }

    public static Object2IntMap<BlockState> currentBlockStateIds() {
        return WorldRenderingSettings.INSTANCE.getBlockStateIds();
    }

    private static void logStageTargets(
            String stage,
            IrisPipelineContext ctx,
            long frame,
            String dim,
            RenderTargets targets,
            ImmutableSet<Integer> flipped) {
        var depth = targets.getDepthTexture();
        var opaqueDepth = targets.getDepthTextureNoTranslucents();
        boolean hasHostCmd = AdoptedDevice.current() instanceof MinecraftDeviceAdapter adapter
                && adapter.frameCommandBuffer() != null;
        String depthDesc = depth == null ? "null"
                : depth.getFormat() + "@" + depth.getWidth(0) + "x" + depth.getHeight(0);
        String noTransDesc = opaqueDepth == null ? "null"
                : opaqueDepth.getFormat() + "@" + opaqueDepth.getWidth(0) + "x" + opaqueDepth.getHeight(0);

        StringBuilder bufferDesc = new StringBuilder();
        var patch = ctx.patch();
        if (patch != null && patch.valid()) {
            Set<Integer> indices = new LinkedHashSet<>();
            indices.addAll(patch.spec().opaqueDrawBuffers());
            indices.addAll(patch.spec().translucentDrawBuffers());
            for (int idx : indices) {
                if (!bufferDesc.isEmpty()) bufferDesc.append(", ");
                RenderTarget rt = idx < targets.getRenderTargetCount() ? targets.get(idx) : null;
                if (rt == null) {
                    bufferDesc.append("colortex").append(idx).append("=unallocated");
                } else {
                    boolean alt = flipped != null && flipped.contains(idx);
                    bufferDesc.append("colortex").append(idx)
                            .append("=").append(rt.getInternalFormat())
                            .append("@").append(rt.getWidth()).append("x").append(rt.getHeight())
                            .append(alt ? "(alt)" : "(main)");
                }
            }
        } else {
            bufferDesc.append("none");
        }

        var session = RenderSessionAccess.current();
        String drawDesc = "none";
        if (session != null && session.hasFrameResources()) {
            var s = session.irisDrawStats();
            drawDesc = "geom=" + s.geometryCount()
                    + ", opaqueDraw=" + s.opaqueDrawCount()
                    + ", temporalDraw=" + s.temporalDrawCount()
                    + ", transDraw=" + s.translucentDrawCount()
                    + ", readback=" + s.hasReadbackCounts()
                    + ", opaqueDepthPub=" + s.opaqueDepthPublished()
                    + ", transDepthPub=" + s.transDepthPublished();
        }
        ModLog.info("Compat: Iris stage telemetry [" + stage + "] gen=" + ctx.generation()
                + ", frame=" + frame
                + ", dim=" + dim
                + ", dhActive=" + ctx.dhActive()
                + ", voxyMacro=" + ctx.voxyMacroActive()
                + ", hostCmd=" + hasHostCmd
                + ", hits={preDef=" + ctx.beforeDeferredHits()
                + ", opaqueRec=" + ctx.opaqueRecordedHits()
                + ", postDef=" + ctx.afterDeferredHits()
                + ", transRec=" + ctx.translucentRecordedHits()
                + ", preComp=" + ctx.beforeCompositeHits()
                + ", depthExports=" + ctx.depthExportCount()
                + ", placeholderClears=" + ctx.placeholderClearHits() + "}"
                + ", [TV/IrisDraw]={" + drawDesc + "}"
                + ", depth=" + depthDesc
                + ", depthNoTrans=" + noTransDesc
                + ", targets=[" + bufferDesc + "]");
    }

    private static String currentDimension() {
        var level = Minecraft.getInstance().level;
        return level == null ? "none" : level.dimension().identifier().toString();
    }

    private IrisBridgeHost() {}
}
