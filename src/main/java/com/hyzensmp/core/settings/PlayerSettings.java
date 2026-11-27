package com.hyzensmp.core.settings;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.storage.PostgresDatabase;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/** Per-player preferences in {@code hyzen_player_settings}, cached while the player is online. */
public final class PlayerSettings implements Listener {

    private final HyzenCore plugin;
    private final PostgresDatabase database;
    private final Map<UUID, Map<String, String>> cache = new ConcurrentHashMap<>();
    // A fast relog runs the new login before the old session's quit, so a load lands here until join.
    private final Map<UUID, Map<String, String>> pending = new ConcurrentHashMap<>();
    private final Map<UUID, CompletableFuture<Void>> writes = new ConcurrentHashMap<>();
    private static final CompletableFuture<Void> DONE = CompletableFuture.completedFuture(null);

    public PlayerSettings(HyzenCore plugin, PostgresDatabase database) {
        this.plugin = plugin;
        this.database = database;
    }

    /** Loaded before the join completes, so the first chat line or /tpa already sees the real value. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED || database == null) {
            return;
        }
        UUID uuid = event.getUniqueId();
        try {
            pending.put(uuid, database.blocking(connection -> {
                Map<String, String> values = new ConcurrentHashMap<>();
                try (PreparedStatement select = connection.prepareStatement(
                        "SELECT key, value FROM hyzen_player_settings WHERE uuid = ?")) {
                    select.setObject(1, uuid);
                    try (ResultSet rows = select.executeQuery()) {
                        while (rows.next()) {
                            values.put(rows.getString(1), rows.getString(2));
                        }
                    }
                }
                return values;
            }));
        } catch (Exception failed) {
            plugin.getLogger().warning("Could not load settings for " + uuid + ", using defaults: " + failed.getMessage());
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        Map<String, String> loaded = pending.remove(event.getPlayer().getUniqueId());
        if (loaded != null) {
            cache.put(event.getPlayer().getUniqueId(), loaded);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        cache.remove(event.getPlayer().getUniqueId());
    }

    public String get(UUID player, Setting setting) {
        Map<String, String> values = cache.get(player);
        return values == null ? setting.fallback() : values.getOrDefault(setting.key(), setting.fallback());
    }

    public boolean enabled(UUID player, Setting setting) {
        return Boolean.parseBoolean(get(player, setting));
    }

    /** Whether the player has ever chosen a value, as opposed to running on the default. */
    public boolean isSet(UUID player, Setting setting) {
        Map<String, String> values = cache.get(player);
        return values != null && values.containsKey(setting.key());
    }

    public void set(Player player, Setting setting, String value) {
        UUID uuid = player.getUniqueId();
        cache.computeIfAbsent(uuid, k -> new ConcurrentHashMap<>()).put(setting.key(), value);
        if (database == null) {
            return;
        }
        // Chained per player: separate pool connections could otherwise commit a quick on/off out of order.
        CompletableFuture<Void> next = writes.compute(uuid, (k, tail) -> (tail == null ? DONE : tail)
                .thenCompose(ignored -> write(player, uuid, setting, value)));
        next.whenComplete((ok, error) -> writes.remove(uuid, next));
    }

    private CompletableFuture<Void> write(Player player, UUID uuid, Setting setting, String value) {
        return database.transaction(connection -> {
            try (PreparedStatement upsert = connection.prepareStatement(
                    "INSERT INTO hyzen_player_settings (uuid, key, value) VALUES (?, ?, ?) "
                            + "ON CONFLICT (uuid, key) DO UPDATE SET value = EXCLUDED.value, updated_at = now()")) {
                upsert.setObject(1, uuid);
                upsert.setString(2, setting.key());
                upsert.setString(3, value);
                upsert.executeUpdate();
                return (Void) null;
            }
        }).exceptionally(error -> {
            plugin.getLogger().warning("Could not save " + setting.key() + " for " + player.getName() + ": " + error.getMessage());
            return null;
        });
    }

    public void set(Player player, Setting setting, boolean value) {
        set(player, setting, String.valueOf(value));
    }

    /** Flips a boolean setting and returns the new value. */
    public boolean toggle(Player player, Setting setting) {
        boolean next = !enabled(player.getUniqueId(), setting);
        set(player, setting, next);
        return next;
    }
}
