package dev.terravista.render;

import dev.terravista.bootstrap.ModLog;
import dev.terravista.compat.IrisCompat;
import dev.terravista.compat.RenderSessionAccess;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;

/** 连接场景提取器的世界切换和渲染重建。 */
public final class ExtractionLifecycle {
    private static final StackWalker STACK_WALKER = StackWalker.getInstance();

    public static void level(LevelRenderer renderer, ClientLevel level) {
        ((RenderSessionAccess)renderer).terravista$level(level);
    }

    public static void rebuild(LevelRenderer renderer) {
        var access = (RenderSessionAccess) renderer;
        var session = access.terravista$session();
        boolean hadSession = session != null;
        boolean drewFirstFrame = session != null && session.hasRecordedFrame();
        var mcLevel = Minecraft.getInstance().level;
        String dim = mcLevel != null ? mcLevel.dimension().identifier().toString() : "none";
        int levelId = mcLevel != null ? System.identityHashCode(mcLevel) : 0;
        int mapId = IrisCompat.currentMaterialMapIdentity();
        String caller = STACK_WALKER.walk(frames -> frames
                .filter(f -> {
                    String cls = f.getClassName();
                    return !cls.startsWith("dev.terravista.")
                            && !cls.equals("net.minecraft.client.renderer.extract.LevelExtractor")
                            && !cls.equals("net.minecraft.client.renderer.LevelRenderer");
                })
                .findFirst()
                .map(f -> f.getClassName() + "#" + f.getMethodName() + ":" + f.getLineNumber())
                .orElse("unknown"));
        ModLog.info("[TV/Lifecycle] rebuild renderer=" + Integer.toHexString(System.identityHashCode(renderer))
                + ", dim=" + dim
                + ", levelId=" + Integer.toHexString(levelId)
                + ", hadSession=" + hadSession
                + ", drewFirstFrame=" + drewFirstFrame
                + ", materialMap=" + Integer.toHexString(mapId)
                + ", caller=" + caller);
        access.terravista$close();
        access.terravista$create();
    }

    private ExtractionLifecycle() {}
}
