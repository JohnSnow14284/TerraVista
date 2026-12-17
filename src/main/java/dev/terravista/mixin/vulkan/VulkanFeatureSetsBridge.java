package dev.terravista.mixin.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import java.util.Set;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.VkPhysicalDeviceDynamicRenderingFeaturesKHR;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** 为 TerraVista 的 Vulkan 远景管线注册 VK_KHR_dynamic_rendering 与 VK_KHR_push_descriptor 扩展及特性。 */
@Mixin(VulkanFeatureSets.class)
public abstract class VulkanFeatureSetsBridge {
    @Unique
    private static final FeatureSet TERRAVISTA_RENDERING = new FeatureSet(
            "TerraVista rendering",
            Set.of(
                    KHRDynamicRendering.VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME,
                    KHRPushDescriptor.VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME),
            Set.of(new VulkanFeature(
                    new VulkanPNextStruct(VkPhysicalDeviceDynamicRenderingFeaturesKHR.class),
                    "dynamicRendering"))
    );

    @Inject(method = "optionalFeatureSets", at = @At("RETURN"))
    private static void terravista$renderingFeatures(CallbackInfoReturnable<Set<FeatureSet>> cir) {
        cir.getReturnValue().add(TERRAVISTA_RENDERING);
    }
}
