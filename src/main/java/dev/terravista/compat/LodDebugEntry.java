package dev.terravista.compat;

import dev.terravista.bootstrap.SessionLifecycle;
import net.minecraft.client.gui.components.debug.DebugGroup;
import net.minecraft.client.gui.components.debug.DebugScreenDisplayer;
import net.minecraft.client.gui.components.debug.DebugScreenEntry;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import java.util.ArrayList;
import java.util.Optional;
import java.util.OptionalInt;

/** 按世界会话与渲染会话分组输出调试信息。 */
public final class LodDebugEntry implements DebugScreenEntry {
    private static final DebugGroup INSTANCE_GROUP = new DebugGroup(
            Component.translatable("debug.group.terravista.instance"), OptionalInt.empty(), Optional.empty()) {};
    private static final DebugGroup RENDER_GROUP = new DebugGroup(
            Component.translatable("debug.group.terravista.render"), OptionalInt.empty(), Optional.empty()) {};

    @Override
    public void display(DebugScreenDisplayer lines, Level level, LevelChunk clientChunk, LevelChunk serverChunk) {
        if (!SessionLifecycle.available()) return;
        var session = SessionLifecycle.current();
        if (session == null) return;
        var renderer = RenderSessionAccess.current();
        var sessionLines = new ArrayList<String>();
        session.debug(sessionLines);
        lines.addToGroup(INSTANCE_GROUP, sessionLines);
        if (renderer != null) {
            var renderLines = new ArrayList<String>();
            renderer.debug(renderLines);
            lines.addToGroup(RENDER_GROUP, renderLines);
        }
    }
}
