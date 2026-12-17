package dev.terravista.mixin.iris;

import dev.terravista.compat.iris.IrisVoxyUniforms;
import net.irisshaders.iris.gl.uniform.UniformHolder;
import net.irisshaders.iris.gl.uniform.UniformUpdateFrequency;
import net.irisshaders.iris.shaderpack.IdMap;
import net.irisshaders.iris.shaderpack.properties.PackDirectives;
import net.irisshaders.iris.uniforms.CommonUniforms;
import net.irisshaders.iris.uniforms.FrameUpdateNotifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 在 Iris 解析 shaders.properties 表达式前注册 Voxy 所需的 vx 系列动态 uniform。 */
@Mixin(value = CommonUniforms.class, remap = false)
public abstract class CommonUniformsBridge {
    @Inject(method = "addNonDynamicUniforms", at = @At("TAIL"))
    private static void terravista$registerVoxyUniforms(
            UniformHolder uniforms,
            IdMap idMap,
            PackDirectives directives,
            FrameUpdateNotifier updateNotifier,
            CallbackInfo ci) {
        uniforms.uniform1f(UniformUpdateFrequency.PER_FRAME, "vxNearPlane", IrisVoxyUniforms::nearPlane);
        uniforms.uniform1f(UniformUpdateFrequency.PER_FRAME, "vxFarPlane", IrisVoxyUniforms::farPlane);
        uniforms.uniform1i(UniformUpdateFrequency.PER_FRAME, "vxRenderDistance", IrisVoxyUniforms::renderDistanceChunks);
        uniforms.uniformMatrix(UniformUpdateFrequency.PER_FRAME, "vxModelView", IrisVoxyUniforms::modelView);
        uniforms.uniformMatrix(UniformUpdateFrequency.PER_FRAME, "vxModelViewInv", IrisVoxyUniforms::modelViewInverse);
        uniforms.uniformMatrix(UniformUpdateFrequency.PER_FRAME, "vxModelViewPrev", IrisVoxyUniforms::modelViewPrevious);
        uniforms.uniformMatrix(UniformUpdateFrequency.PER_FRAME, "vxProj", IrisVoxyUniforms::projection);
        uniforms.uniformMatrix(UniformUpdateFrequency.PER_FRAME, "vxProjInv", IrisVoxyUniforms::projectionInverse);
        uniforms.uniformMatrix(UniformUpdateFrequency.PER_FRAME, "vxProjPrev", IrisVoxyUniforms::projectionPrevious);
    }
}
