package com.hyzensmp.core.util;

import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent;

import java.util.concurrent.CompletableFuture;

/**
 * The single place teleports happen. On Folia {@code Entity#teleport} does not exist; every move
 * goes through {@link Player#teleportAsync}, which returns a future that resolves once the
 * destination chunk is loaded and the move applied (or false if it was denied / the player left).
 * Spawn, homes and TPA all funnel through here so the async failure paths are handled in one spot.
 */
public final class Teleports {

    private Teleports() {
    }

    /**
     * Teleport a player, plugin-caused. Safe to call from the player's own region/entity thread
     * (where command handlers already run). Returns the async result.
     */
    public static CompletableFuture<Boolean> to(Player player, Location destination) {
        return player.teleportAsync(destination, PlayerTeleportEvent.TeleportCause.PLUGIN);
    }

    /**
     * Run {@code after(success)} back on the player's entity scheduler once the teleport resolves,
     * so follow-up work (messages, effects) touches the player on the correct thread. If the player
     * has logged off by then the callback is skipped.
     */
    public static void thenOnEntity(Player player, org.bukkit.plugin.Plugin plugin,
                                     CompletableFuture<Boolean> teleport,
                                     java.util.function.Consumer<Boolean> after) {
        teleport.whenComplete((success, error) -> {
            EntityScheduler scheduler = player.getScheduler();
            scheduler.run(plugin, t -> after.accept(error == null && Boolean.TRUE.equals(success)), null);
        });
    }
}
