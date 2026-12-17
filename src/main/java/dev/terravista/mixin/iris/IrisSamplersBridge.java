package dev.terravista.mixin.iris;

import dev.terravista.compat.iris.IrisBridgeHost;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.samplers.IrisSamplers;
import net.irisshaders.iris.targets.RenderTargets;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 向 Iris 的世界与合成阶段采样器表注册 vxDepthTexOpaque 与 vxDepthTexTrans。 */
@Mixin(value = IrisSamplers.class, remap = false)
public abstract class IrisSamplersBridge {
    @Inject(method = "addWorldDepthSamplers", at = @At("TAIL"))
    private static void terravista$addWorldVoxyDepthSamplers(
            SamplerHolder samplers, RenderTargets renderTargets, CallbackInfo ci) {
        terravista$registerVoxyDepthSamplers(samplers, renderTargets);
    }

    @Inject(method = "addCompositeSamplers", at = @At("TAIL"))
    private static void terravista$addCompositeVoxyDepthSamplers(
            SamplerHolder samplers, RenderTargets renderTargets, CallbackInfo ci) {
        terravista$registerVoxyDepthSamplers(samplers, renderTargets);
    }

    @Unique
    private static void terravista$registerVoxyDepthSamplers(SamplerHolder samplers, RenderTargets renderTargets) {
        samplers.addTextureSampler(
                new SamplerHolder.TextureBinding(
                        "vxDepthTexOpaque",
                        () -> IrisBridgeHost.currentOpaqueDepthView(renderTargets),
                        () -> GlSampler.NEAREST),
                false,
                "vxDepthTexOpaque");
        samplers.addTextureSampler(
                new SamplerHolder.TextureBinding(
                        "vxDepthTexTrans",
                        () -> IrisBridgeHost.currentTransDepthView(renderTargets),
                        () -> GlSampler.NEAREST),
                false,
                "vxDepthTexTrans");
    }
}
