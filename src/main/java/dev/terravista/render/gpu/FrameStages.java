package dev.terravista.render.gpu;

import dev.terravista.model.ModelBakingService;
import dev.terravista.config.ClientOptions;
import dev.terravista.render.VisibleBoundsBuffer;
import dev.terravista.render.tree.RenderRadius;
import dev.terravista.render.tree.TreePipeline;

/** 按帧顺序连接远景绘制、树更新和帧末CPU工作。 */
final class FrameStages {
    private final CompositePass composite;
    private final BoundsPass bounds;
    private final VisibleBoundsBuffer visible;
    private final TerrainDraws terrain;
    private final VulkanReadbacks readbacks;
    private final TreePipeline tree;
    private final GpuVisibilityCleaner cleaner;
    private final LodTraversal traversal;
    private final AmbientOcclusionPass occlusion;
    private final VulkanUploads uploads;
    private final RenderRadius radius;
    private final ModelBakingService models;

    FrameStages(CompositePass composite, BoundsPass bounds, VisibleBoundsBuffer visible, TerrainDraws terrain,
                VulkanReadbacks readbacks, TreePipeline tree, GpuVisibilityCleaner cleaner, LodTraversal traversal,
                AmbientOcclusionPass occlusion, VulkanUploads uploads, RenderRadius radius, ModelBakingService models) {
        this.composite = composite;
        this.bounds = bounds;
        this.visible = visible;
        this.terrain = terrain;
        this.readbacks = readbacks;
        this.tree = tree;
        this.cleaner = cleaner;
        this.traversal = traversal;
        this.occlusion = occlusion;
        this.uploads = uploads;
        this.radius = radius;
        this.models = models;
    }

    void record(FrameAttachments frame) {
        var view = frame.view();
        boolean hidden = CompositePass.hiddenByFog(view);
        recordOpaque(frame, hidden);
        if (!hidden) {
            recordTranslucent(frame);
            recordVanillaComposite(frame);
        }
        finishCpuFrame(view);
    }

    void recordOpaque(FrameAttachments frame) {
        recordOpaque(frame, CompositePass.hiddenByFog(frame.view()));
    }

    private void recordOpaque(FrameAttachments frame, boolean hidden) {
        var view = frame.view();
        composite.initialize(frame);
        bounds.record(view, visible);
        terrain.publish(view);
        terrain.opaque(view, false);
        DepthSetupPass.sampled(view);
        view.depthPyramid.build(view.attachments.depthSampleView, view.state.width, view.state.height);
        DepthSetupPass.attachment(view);
        readbacks.tick();
        tree.tick(traversal.nodes(), cleaner);
        cleaner.processFrame(traversal.nodes());
        traversal.record(view);
        terrain.build(view);
        if (!hidden) {
            terrain.temporal(view);
        }
    }

    void recordTranslucent(FrameAttachments frame) {
        var view = frame.view();
        occlusion.record(view, frame.depth(), frame.depthLayout());
        terrain.translucent(view);
    }

    void recordVanillaComposite(FrameAttachments frame) {
        DepthSetupPass.sampled(frame.view());
        composite.recordVisible(frame);
    }

    void finishCpuFrame(VulkanViewTargets view) {
        uploads.tick();
        var pressure = ClientOptions.CONFIG.pressure();
        radius.process(view.state.cameraX, view.state.cameraZ, pressure.rootColumns);
        models.tick(pressure.modelNanos);
    }
}
