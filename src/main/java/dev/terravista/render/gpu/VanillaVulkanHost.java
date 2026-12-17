package dev.terravista.render.gpu;

import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.terravista.render.DepthConvention;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL;

/** 原版与 Sodium 路径下的默认 Vulkan 宿主实现。 */
public final class VanillaVulkanHost implements RenderHost {
    private final DepthConvention convention;
    private final int colourLayout;
    private final int depthLayout;

    public VanillaVulkanHost(DepthConvention convention) {
        this(convention, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL);
    }

    public VanillaVulkanHost(DepthConvention convention, int colourLayout, int depthLayout) {
        this.convention = convention;
        this.colourLayout = colourLayout;
        this.depthLayout = depthLayout;
    }

    @Override
    public DepthConvention depthConvention() {
        return convention;
    }

    @Override
    public FrameAttachments attachments(VulkanViewTargets view, RenderTarget target) {
        return new FrameAttachments(
                view,
                target.getColorTextureView(),
                target.getDepthTextureView(),
                target.width,
                target.height,
                colourLayout,
                depthLayout
        );
    }
}
