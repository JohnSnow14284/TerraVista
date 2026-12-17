package dev.terravista.compat;

import dev.terravista.bootstrap.CommonEntrypoint;
import dev.terravista.bootstrap.SessionLifecycle;
import net.minecraft.ChatFormatting;
import net.minecraft.client.core.registries.ClientRegistries;
import net.minecraft.client.gui.components.debug.DebugScreenEntry;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.neoforged.neoforge.registries.RegisterEvent;
import java.util.List;

/** 注册版本与远景运行状态条目。 */
public final class DebugRegistration {
    private static final ResourceKey<DebugScreenEntry> VERSION_KEY =
            ResourceKey.create(ClientRegistries.DEBUG_SCREEN_ENTRY, Identifier.fromNamespaceAndPath("terravista", "version"));
    private static final ResourceKey<DebugScreenEntry> DEBUG_KEY =
            ResourceKey.create(ClientRegistries.DEBUG_SCREEN_ENTRY, Identifier.fromNamespaceAndPath("terravista", "debug"));

    private DebugRegistration() {}

    public static void register(RegisterEvent event) {
        event.register(ClientRegistries.DEBUG_SCREEN_ENTRY, helper -> {
            helper.register(VERSION_KEY, (lines, level, clientChunk, serverChunk) -> {
                if (!SessionLifecycle.available()) {
                    lines.addPriorityLine(ChatFormatting.RED + "TerraVista " + CommonEntrypoint.version());
                    return;
                }
                if (SessionLifecycle.current() == null) {
                    lines.addPriorityLine(ChatFormatting.YELLOW + "TerraVista " + CommonEntrypoint.version());
                    return;
                }
                lines.addPriorityLine((RenderSessionAccess.current() == null ? ChatFormatting.DARK_GREEN : ChatFormatting.GREEN)
                        + "TerraVista " + CommonEntrypoint.version());
            });
            helper.register(DEBUG_KEY, new LodDebugEntry());
        });
    }

    public static void beforeSort(boolean overlayVisible, List<ResourceKey<DebugScreenEntry>> enabled) {
        if (overlayVisible && !enabled.contains(VERSION_KEY)) {
            enabled.add(VERSION_KEY);
        }
    }
}
