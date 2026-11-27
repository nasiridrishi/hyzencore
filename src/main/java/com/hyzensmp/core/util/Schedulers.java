package com.hyzensmp.core.util;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;

import java.util.concurrent.TimeUnit;

/**
 * Thin wrappers over Folia's regionised schedulers so feature code never touches
 * {@code BukkitScheduler} (which does not exist on Folia) and never runs work on the
 * wrong thread.
 *
 * <ul>
 *   <li>{@link #global} / {@link #globalLater} — server-wide state, runs on the global region thread.</li>
 *   <li>{@link #region} — work tied to a location; runs on the thread owning that region.</li>
 *   <li>{@link #entity} / {@link #entityLater} — work that follows a player/entity across region boundaries.</li>
 *   <li>{@link #async} — all disk / network I/O; never touches world state directly.</li>
 * </ul>
 */
public final class Schedulers {

    private Schedulers() {
    }

    /** Run on the global region thread (server-wide state). */
    public static void global(Plugin plugin, Runnable task) {
        Bukkit.getGlobalRegionScheduler().run(plugin, t -> task.run());
    }

    /** Run on the global region thread after a delay in ticks (minimum 1). */
    public static void globalLater(Plugin plugin, Runnable task, long delayTicks) {
        Bukkit.getGlobalRegionScheduler().runDelayed(plugin, t -> task.run(), Math.max(1L, delayTicks));
    }

    /** Run repeatedly on the global region thread (minimums of 1 tick enforced). */
    public static void globalTimer(Plugin plugin, Runnable task, long initialDelayTicks, long periodTicks) {
        Bukkit.getGlobalRegionScheduler().runAtFixedRate(
                plugin, t -> task.run(), Math.max(1L, initialDelayTicks), Math.max(1L, periodTicks));
    }

    /** Run on the thread owning the region that contains {@code location}. */
    public static void region(Plugin plugin, Location location, Runnable task) {
        Bukkit.getRegionScheduler().run(plugin, location, t -> task.run());
    }

    /**
     * Run on the thread currently ticking {@code entity}, following it across region moves.
     * {@code retired} runs instead if the entity is removed before the task fires. Returns false, and
     * runs neither, if the entity was already gone when this was called.
     */
    public static boolean entity(Plugin plugin, Entity entity, Runnable task, Runnable retired) {
        return entity.getScheduler().run(plugin, t -> task.run(), retired) != null;
    }

    /** As {@link #entity}, after a delay in ticks (minimum 1). */
    public static void entityLater(Plugin plugin, Entity entity, Runnable task, Runnable retired,
                                   long delayTicks) {
        entity.getScheduler().runDelayed(plugin, t -> task.run(), retired, Math.max(1L, delayTicks));
    }

    /** Run immediately on the async pool. Use for ALL disk and network I/O. */
    public static void async(Plugin plugin, Runnable task) {
        Bukkit.getAsyncScheduler().runNow(plugin, t -> task.run());
    }

    /** Run on the async pool after a real-time delay. */
    public static void asyncLater(Plugin plugin, Runnable task, long delay, TimeUnit unit) {
        Bukkit.getAsyncScheduler().runDelayed(plugin, t -> task.run(), delay, unit);
    }
}
