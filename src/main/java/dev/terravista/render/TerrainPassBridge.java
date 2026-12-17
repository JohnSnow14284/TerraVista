package dev.terravista.render;

import dev.terravista.compat.IrisCompat;
import dev.terravista.compat.RenderSessionAccess;
import dev.terravista.render.gpu.AdoptedDevice;
import dev.terravista.render.gpu.MinecraftDeviceAdapter;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.minecraft.client.Minecraft;

/** 保留当前地形帧参数并在宿主通道结束后提交远景或推进停绘维护。 */
public final class TerrainPassBridge {
    private static ChunkRenderMatrices capturedMatrices;
    private static CameraTransform origin;
    private static boolean submitted;

    public static void capture(ChunkRenderMatrices matrices, double x, double y, double z) {
        capturedMatrices = matrices;
        origin = new CameraTransform(x, y, z);
        submitted = false;
    }

    public static boolean hasCapturedFrame() {
        return capturedMatrices != null && origin != null;
    }

    public static ChunkRenderMatrices capturedMatrices() {
        return capturedMatrices;
    }

    public static CameraTransform capturedOrigin() {
        return origin;
    }

    public static boolean requiresOwnPass() {
        if (capturedMatrices == null || !GraphicsMode.nativeVulkan() || !IrisCompat.shouldRunVanillaPass()) {
            return false;
        }
        if (!(AdoptedDevice.current() instanceof MinecraftDeviceAdapter)) {
            return false;
        }
        var session = RenderSessionAccess.current();
        return session != null && session.hasFrameResources();
    }

    public static void submitOpaque() {
        if (capturedMatrices == null || submitted) return;
        submitted = true;
        if (!IrisCompat.shouldRunVanillaPass()) return;
        var renderer = Minecraft.getInstance().gameRenderer;
        var target = renderer.mainRenderTarget();
        if (GraphicsMode.nativeVulkan() && AdoptedDevice.current() instanceof MinecraftDeviceAdapter adapter) {
            var session = RenderSessionAccess.current();
            if (session != null && session.hasFrameResources()) {
                session.record(target, adapter, capturedMatrices, origin.x, origin.y, origin.z);
            }
        }
    }

    /** 在持续停绘时于主视图每帧推进一次 GPU 回收与瞬态附件清理。 */
    public static void tickYieldedFrame() {
        var session = RenderSessionAccess.current();
        if (session != null && session.hasFrameResources()) {
            session.tickYielded();
        }
    }

    public static void finishTranslucent() {
        capturedMatrices = null;
        origin = null;
        submitted = false;
    }

    private TerrainPassBridge() {}
}
