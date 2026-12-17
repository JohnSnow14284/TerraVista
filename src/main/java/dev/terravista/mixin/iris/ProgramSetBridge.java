package dev.terravista.mixin.iris;

import dev.terravista.compat.iris.IrisBridgeHost;
import dev.terravista.compat.iris.ProgramSetPatchAccess;
import dev.terravista.compat.iris.VoxyPatchSpec;
import java.util.function.Function;
import net.irisshaders.iris.shaderpack.ShaderPack;
import net.irisshaders.iris.shaderpack.include.AbsolutePackPath;
import net.irisshaders.iris.shaderpack.programs.ProgramSet;
import net.irisshaders.iris.shaderpack.properties.ShaderProperties;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 在每个维度 ProgramSet 构造完成时解析并记录其 Voxy 协议清单。 */
@Mixin(value = ProgramSet.class, remap = false)
public abstract class ProgramSetBridge implements ProgramSetPatchAccess {
    @Unique private VoxyPatchSpec.ParseResult terravista$voxyPatch;
    @Unique private String terravista$packDirectory;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void terravista$inspectVoxyPatch(
            AbsolutePackPath directory,
            Function<AbsolutePackPath, String> sourceProvider,
            ShaderProperties shaderProperties,
            ShaderPack pack,
            CallbackInfo ci) {
        terravista$packDirectory = directory.getPathString();
        terravista$voxyPatch = IrisBridgeHost.inspectProgramSet(directory, sourceProvider);
    }

    @Override
    public VoxyPatchSpec.ParseResult terravista$voxyPatch() {
        return terravista$voxyPatch;
    }

    @Override
    public String terravista$packDirectory() {
        return terravista$packDirectory;
    }
}
