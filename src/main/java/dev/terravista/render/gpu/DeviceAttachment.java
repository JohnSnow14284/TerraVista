package dev.terravista.render.gpu;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import dev.terravista.bootstrap.ModLog;
import java.util.ArrayList;
import java.util.List;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VKCapabilitiesDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceDynamicRenderingFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPhysicalDevicePushDescriptorPropertiesKHR;

/** 连接宿主设备的注册、后端释放和适配器清除。 */
public final class DeviceAttachment {
    public static void attach(com.mojang.renderpearl.backend.vulkan.VulkanDevice device, FeatureSet features) {
        try {
            List<String> missing = new ArrayList<>();
            boolean hasDynamicRenderingExt = features.extensions()
                    .contains(KHRDynamicRendering.VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME);
            if (!hasDynamicRenderingExt) {
                missing.add("extension " + KHRDynamicRendering.VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME);
            }
            boolean hasPushDescriptorExt = features.extensions()
                    .contains(KHRPushDescriptor.VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME);
            if (!hasPushDescriptorExt) {
                missing.add("extension " + KHRPushDescriptor.VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME);
            }
            boolean hasDynamicRenderingFeature = features.features().contains(new VulkanFeature(
                    new VulkanPNextStruct(VkPhysicalDeviceDynamicRenderingFeaturesKHR.class), "dynamicRendering"));
            if (!hasDynamicRenderingFeature) {
                missing.add("feature dynamicRendering");
            }

            VKCapabilitiesDevice caps = device.vkDevice().getCapabilities();
            if (caps.vkCmdBeginRenderingKHR == 0L) missing.add("entrypoint vkCmdBeginRenderingKHR");
            if (caps.vkCmdEndRenderingKHR == 0L) missing.add("entrypoint vkCmdEndRenderingKHR");
            if (caps.vkCmdPushDescriptorSetKHR == 0L) missing.add("entrypoint vkCmdPushDescriptorSetKHR");

            int maxPushDescriptors = 0;
            if (hasPushDescriptorExt) {
                try (var stack = MemoryStack.stackPush()) {
                    var pushProps = VkPhysicalDevicePushDescriptorPropertiesKHR.calloc(stack).sType$Default();
                    var props2 = VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(pushProps.address());
                    VK11.vkGetPhysicalDeviceProperties2(device.vkDevice().getPhysicalDevice(), props2);
                    maxPushDescriptors = pushProps.maxPushDescriptors();
                }
                if (maxPushDescriptors < PipelineLayouts.REQUIRED_PUSH_DESCRIPTORS) {
                    missing.add("maxPushDescriptors=" + maxPushDescriptors
                            + " (<" + PipelineLayouts.REQUIRED_PUSH_DESCRIPTORS + ")");
                }
            }

            if (!missing.isEmpty()) {
                ModLog.warn("Render: TerraVista: Vulkan host device lacks required capabilities ("
                        + String.join(", ", missing)
                        + "); TerraVista rendering disabled, vanilla rendering and fog preserved.");
                AdoptedDevice.clear();
                return;
            }

            boolean indirectCount = features.features().contains(
                    new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "drawIndirectCount"))
                    && caps.vkCmdDrawIndexedIndirectCount != 0L;
            AdoptedDevice.register(new MinecraftDeviceAdapter(device, indirectCount));
            ModLog.info("Render: TerraVista: adopted Minecraft's Vulkan device (dynamicRendering=KHR, pushDescriptor=KHR[max="
                    + maxPushDescriptors + ", required=" + PipelineLayouts.REQUIRED_PUSH_DESCRIPTORS
                    + "], drawIndirectCount=" + indirectCount + ")");
        } catch (Throwable failure) {
            ModLog.warn("Render: TerraVista: failed to register Vulkan host adapter, TerraVista will be inactive: " + failure);
            AdoptedDevice.clear();
        }
    }

    public static void detach() {
        try {
            NativeRendererBackend.close();
        } finally {
            AdoptedDevice.clear();
        }
    }

    private DeviceAttachment() {}
}
