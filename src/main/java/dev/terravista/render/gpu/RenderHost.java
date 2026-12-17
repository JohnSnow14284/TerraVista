package dev.terravista.render.gpu;

import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.terravista.render.DepthConvention;

/** 抽象宿主渲染目标与深度约定，为原版与 Iris 等不同宿主管线提供统一入口。 */
public interface RenderHost {
    DepthConvention depthConvention();

    FrameAttachments attachments(VulkanViewTargets view, RenderTarget target);
}
