package dev.terravista.render.gpu;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL;

/**
 * 携带当前帧的宿主附件、尺寸、图像布局及远景视口。
 * 布局参数仅描述宿主在进入与退出远景阶段时所处/期望的图像布局；调用方仍需确保前序写入与后续读取之间的内存同步。
 */
public record FrameAttachments(VulkanViewTargets view, GpuTextureView colour, GpuTextureView depth,
                               int width, int height, int colourLayout, int depthLayout) {
    public FrameAttachments(VulkanViewTargets view, GpuTextureView colour, GpuTextureView depth,
                            int width, int height) {
        this(view, colour, depth, width, height, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL);
    }
}
