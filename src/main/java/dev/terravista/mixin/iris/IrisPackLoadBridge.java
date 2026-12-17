package dev.terravista.mixin.iris;

import com.google.common.collect.ImmutableList;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.terravista.bootstrap.ModLog;
import dev.terravista.compat.iris.IrisBridgeHost;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.gl.buffer.ShaderStorageBufferHolder;
import net.irisshaders.iris.helpers.StringPair;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shaderpack.ShaderPack;
import net.irisshaders.iris.shaderpack.materialmap.NamespacedId;
import net.irisshaders.iris.shaderpack.programs.ProgramSet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/** 在加载含 voxy.json 的光影包时注入 VOXY=3 宏，并在编译/建管线失败时执行单次无宏回退。 */
@Mixin(value = Iris.class, remap = false)
public abstract class IrisPackLoadBridge {
    @Shadow private static ShaderPack currentPack;

    @Shadow public static void loadShaderpack() {}
    @Shadow public static NamespacedId getCurrentDimension() { return null; }

    @WrapOperation(
            method = "loadExternalShaderpack",
            at = @At(
                    value = "NEW",
                    target = "(Ljava/nio/file/Path;Ljava/util/Map;Lcom/google/common/collect/ImmutableList;Z)Lnet/irisshaders/iris/shaderpack/ShaderPack;"))
    private static ShaderPack terravista$injectVoxyMacro(
            Path root,
            Map<String, String> changedConfigs,
            ImmutableList<StringPair> environmentDefines,
            boolean isZip,
            Operation<ShaderPack> original) throws IOException {
        if (IrisBridgeHost.shouldInjectVoxyMacro(root)) {
            ImmutableList<StringPair> updated = ImmutableList.<StringPair>builder()
                    .addAll(environmentDefines)
                    .add(new StringPair("VOXY", "3"))
                    .build();
            IrisBridgeHost.markVoxyMacroInjected(true);
            return original.call(root, changedConfigs, updated, isZip);
        }
        IrisBridgeHost.markVoxyMacroInjected(false);
        return original.call(root, changedConfigs, environmentDefines, isZip);
    }

    @WrapOperation(
            method = "createPipeline",
            at = @At(
                    value = "NEW",
                    target = "(Lnet/irisshaders/iris/shaderpack/programs/ProgramSet;)Lnet/irisshaders/iris/pipeline/IrisRenderingPipeline;"))
    private static IrisRenderingPipeline terravista$fallbackWithoutVoxy(
            ProgramSet programs, Operation<IrisRenderingPipeline> original) {
        try {
            return original.call(programs);
        } catch (RuntimeException failure) {
            if (!IrisBridgeHost.canFallbackRetry()) {
                throw failure;
            }
            IrisBridgeHost.beginFallbackRetry();
            try {
                ModLog.warn("Compat: Iris pipeline creation failed with VOXY=3; retrying once without VOXY macro.", failure);
                ShaderStorageBufferHolder.forceDeleteBuffers();
                Iris.loadShaderpack();
                if (currentPack == null) {
                    throw failure;
                }
                ProgramSet retryPrograms = currentPack.getProgramSet(Iris.getCurrentDimension());
                return original.call(retryPrograms);
            } finally {
                IrisBridgeHost.endFallbackRetry();
            }
        }
    }
}
