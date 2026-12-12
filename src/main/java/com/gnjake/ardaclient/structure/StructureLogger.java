package com.gnjake.ardaclient.structure;

import com.gnjake.ardaclient.ArdaClient;
import com.gnjake.ardaclient.config.ArdaStore;
import com.gnjake.ardaclient.gui.ArdaTheme;
import com.gnjake.ardaclient.mixin.BossHealthOverlayAccessor;
import com.gnjake.ardaclient.waypoint.SkirmishWaypoints;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.LerpingBossEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

/**
 * Tunnel completions: a "Chronicle: Tunnel Tier N" message marks the nearest known spawner complete, until Harad's
 * next refresh. A "Tunnel Tier N (resets in ...)" boss bar means someone has already run the spawner the player is at, so
 * it's marked complete too. Tiers change with every refresh, so they aren't kept. Recording new structures is left to
 * developer builds ({@code structure.dev}).
 */
public final class StructureLogger {
    private static final Pattern TUNNEL_DONE = Pattern.compile("(?i)^\\s*Chronicle(?:\\s+Advanced!)?:?\\s*Tunnel\\s+Tier\\s+\\d+");
    private static final Pattern REFRESHED = Pattern.compile("(?i)\\[Harad\\]\\s*Camps/Loot/Tunnels/Caverns refreshed");
    /** The boss bar at a spawner someone has already run. The tier is drawn with the server's own font. */
    private static final Pattern TUNNEL_RESETTING = Pattern.compile("(?i)Tunnel\\s+Tier\\b.*\\(\\s*resets\\s+in\\s+([^)]*)\\)");
    private static final double COMPLETION_RANGE = 48.0;
    /** The resetting bar only shows close to the spawner, so it's matched to a nearer one than a completion message. */
    private static final double RESETTING_RANGE = 24.0;

    private StructureLogger() {
    }

    public static boolean inHarad(Minecraft minecraft) {
        return minecraft.level != null && minecraft.level.dimension() == SkirmishWaypoints.HARAD;
    }

    public static void onMessage(Component message) {
        Minecraft minecraft = Minecraft.getInstance();
        if (message == null || minecraft.player == null || minecraft.level == null) {
            return;
        }

        String text = message.getString().replaceAll("(?i)§[0-9a-fk-or]", "");
        if (REFRESHED.matcher(text).find()) {
            StructureLog.clearCompleted();
            return;
        }

        if (TUNNEL_DONE.matcher(text).find() && ArdaStore.data.tunnelCompletion && inHarad(minecraft)) {
            tunnelCompleted(minecraft);
        }
    }

    /** Marks the spawner the player is at complete when its boss bar says it's waiting to reset. */
    public static void checkBossBars(Minecraft minecraft) {
        if (!ArdaStore.data.tunnelCompletion || minecraft.player == null || !inHarad(minecraft)) {
            return;
        }

        BossHealthOverlayAccessor overlay = (BossHealthOverlayAccessor)minecraft.gui.hud.getBossOverlay();
        for (LerpingBossEvent bar : overlay.ardaClient$events().values()) {
            Matcher resetting = TUNNEL_RESETTING.matcher(bar.getName().getString().replaceAll("(?i)§[0-9a-fk-or]", ""));
            if (!resetting.find()) {
                continue;
            }

            StructureLog.Structure entry = StructureLog.nearest(StructureLog.Kind.TUNNEL, minecraft.player.blockPosition(), RESETTING_RANGE);
            if (entry != null && !entry.completed()) {
                entry.completedAt = System.currentTimeMillis();
                StructureLog.save();
                tell(minecraft, "Tunnel at " + coordinates(entry) + " was already run. It resets in " + resetting.group(1).strip() + ".");
            }

            return;
        }
    }

    private static void tunnelCompleted(Minecraft minecraft) {
        BlockPos here = minecraft.player.blockPosition();
        StructureLog.Structure entry = StructureLog.nearest(StructureLog.Kind.TUNNEL, here, COMPLETION_RANGE);
        if (entry == null) {
            return;
        }

        entry.completedAt = System.currentTimeMillis();
        StructureLog.save();
        tell(minecraft, "Tunnel at " + coordinates(entry) + " complete.");
    }

    public static String coordinates(StructureLog.Structure entry) {
        return entry.x + ", " + entry.y + ", " + entry.z;
    }

    public static void tell(Minecraft minecraft, String text) {
        ArdaClient.LOG.info("Structures: {}", text);
        if (minecraft.player != null) {
            minecraft.player.sendSystemMessage(ArdaTheme.accentComponent("[Structures]").append(" ")
                .append(Component.literal(text).withColor(ArdaTheme.TEXT & 0xFFFFFF)));
        }
    }
}
