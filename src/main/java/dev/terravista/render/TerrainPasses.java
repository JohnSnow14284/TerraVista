package dev.terravista.render;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import dev.terravista.compat.IrisCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import java.util.Optional;
import java.util.OptionalDouble;

/** 在原版地形与透明通道之间安排远景提交和帧清理。 */
public final class TerrainPasses {
    private static RenderPass featuresPass;
    private static boolean mainPassClosed;

    public static void solid(ChunkSectionsToRender sections, ChunkSectionsToRender.ImprovedFogTextures fogTextures,
            FeatureRenderDispatcher.PreparedFrame features, RenderPass terrain, boolean hasWaterMask,
            Operation<Void> original) {
        mainPassClosed = false;
        try {
            original.call(sections, fogTextures, features, terrain, hasWaterMask);
        } finally {
            if (featuresPass != null) {
                var pass = featuresPass;
                featuresPass = null;
                pass.close();
            }
        }
    }

    /** 地形深度合成完成后再绘制实体和特效。 */
    public static RenderPass beforeFeatures(RenderPass terrain) {
        if (!TerrainPassBridge.requiresOwnPass()) return terrain;
        terrain.close();
        mainPassClosed = true;
        TerrainPassBridge.submitOpaque();
        featuresPass = mainPass("Terrain features after TerraVista");
        RenderSystem.bindDefaultUniforms(featuresPass);
        return featuresPass;
    }

    /** 增强雾分支在 executeSolid 之后绘制天空时，若原通道已关闭则使用有效的替代通道。 */
    public static void blitSky(LevelRenderer renderer, RenderPass renderPass, GpuSampler nearestSampler,
            Operation<Void> original) {
        if (!mainPassClosed) {
            original.call(renderer, renderPass, nearestSampler);
            return;
        }
        try (RenderPass skyPass = mainPass("Terrain sky blit after TerraVista")) {
            RenderSystem.bindDefaultUniforms(skyPass);
            original.call(renderer, skyPass, nearestSampler);
        }
    }

    public static void classicTransparency(LevelRenderer renderer, ChunkSectionsToRender sections,
            ChunkSectionsToRender.ImprovedFogTextures fogTextures, FeatureRenderDispatcher.PreparedFrame features,
            RenderPass solid, boolean hasWaterMask, Operation<Void> original) {
        if (mainPassClosed) {
            try (RenderPass water = mainPass("Terrain classic transparency after TerraVista")) {
                RenderSystem.bindDefaultUniforms(water);
                original.call(renderer, sections, fogTextures, features, water, hasWaterMask);
            }
            return;
        }
        if (!TerrainPassBridge.requiresOwnPass()) {
            original.call(renderer, sections, fogTextures, features, solid, hasWaterMask);
            return;
        }
        solid.close();
        mainPassClosed = true;
        TerrainPassBridge.submitOpaque();
        try (RenderPass water = mainPass("Terrain classic transparency after TerraVista")) {
            RenderSystem.bindDefaultUniforms(water);
            original.call(renderer, sections, fogTextures, features, water, hasWaterMask);
        }
    }

    public static void terrainClosed(boolean useOit) {
        if (IrisCompat.shouldTickYielded()) {
            TerrainPassBridge.tickYieldedFrame();
        } else if (IrisCompat.shouldRunVanillaPass()) {
            TerrainPassBridge.submitOpaque();
        }
        mainPassClosed = false;
        if (!useOit) TerrainPassBridge.finishTranslucent();
    }

    private static RenderPass mainPass(String name) {
        var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        return RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                () -> name, RenderPassLayouts.COLOR_DEPTH, target.getColorTextureView(), Optional.empty(),
                target.getDepthTextureView(), OptionalDouble.empty());
    }

    private TerrainPasses() {}
}
