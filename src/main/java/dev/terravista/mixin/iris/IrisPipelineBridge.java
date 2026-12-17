package dev.terravista.mixin.iris;

import com.google.common.collect.ImmutableSet;
import dev.terravista.compat.iris.IrisBridgeHost;
import dev.terravista.compat.iris.IrisPipelineContext;
import net.irisshaders.iris.compat.dh.DHCompat;
import net.irisshaders.iris.gl.buffer.ShaderStorageBufferHolder;
import net.irisshaders.iris.pipeline.CustomTextureManager;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shaderpack.programs.ProgramSet;
import net.irisshaders.iris.targets.RenderTargets;
import net.irisshaders.iris.uniforms.buffer.FrameUniforms;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 在 IrisRenderingPipeline 的创建、deferred 前后、composite 前与销毁阶段提供独立上下文挂接。 */
@Mixin(value = IrisRenderingPipeline.class, remap = false)
public abstract class IrisPipelineBridge {
    @Shadow @Final private RenderTargets renderTargets;
    @Shadow @Final private ImmutableSet<Integer> flippedAfterPrepare;
    @Shadow @Final private ImmutableSet<Integer> flippedAfterTranslucent;
    @Shadow @Final private DHCompat dhCompat;
    @Shadow @Final private FrameUniforms frameUniforms;
    @Shadow @Final private CustomTextureManager customTextureManager;
    @Shadow private ShaderStorageBufferHolder shaderStorageBufferHolder;

    @Unique private IrisPipelineContext terravista$context;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void terravista$onCreate(ProgramSet programSet, CallbackInfo ci) {
        boolean dhActive = dhCompat != null && dhCompat.getInstance() != null;
        terravista$context = IrisBridgeHost.onPipelineCreated(
                programSet, renderTargets, flippedAfterPrepare, flippedAfterTranslucent, dhActive);
    }

    @Inject(
            method = "beginLevelRendering",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/irisshaders/iris/uniforms/custom/CustomUniforms;update()V",
                    shift = At.Shift.BEFORE))
    private void terravista$onBeginLevelRendering(CallbackInfo ci) {
        IrisBridgeHost.onBeginLevelRendering(terravista$context, renderTargets);
    }

    @Inject(
            method = "beginTranslucents",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/irisshaders/iris/pipeline/CompositeRenderer;renderAll()V",
                    shift = At.Shift.BEFORE))
    private void terravista$beforeDeferred(CallbackInfo ci) {
        IrisBridgeHost.onBeforeDeferred(
                terravista$context,
                renderTargets,
                flippedAfterPrepare,
                frameUniforms,
                shaderStorageBufferHolder,
                customTextureManager);
    }

    @Inject(
            method = "beginTranslucents",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/irisshaders/iris/pipeline/CompositeRenderer;renderAll()V",
                    shift = At.Shift.AFTER))
    private void terravista$afterDeferred(CallbackInfo ci) {
        IrisBridgeHost.onAfterDeferred(terravista$context, renderTargets);
    }

    @Inject(method = "finalizeLevelRendering", at = @At("HEAD"))
    private void terravista$beforeComposite(CallbackInfo ci) {
        IrisBridgeHost.onBeforeComposite(terravista$context);
    }

    @Inject(method = "destroy", at = @At("HEAD"))
    private void terravista$onDestroy(CallbackInfo ci) {
        IrisBridgeHost.onPipelineDestroyed(terravista$context);
    }
}
