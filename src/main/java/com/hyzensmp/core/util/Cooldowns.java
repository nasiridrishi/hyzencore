package com.hyzensmp.core.util;

import com.hyzensmp.core.HyzenCore;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class Cooldowns implements Listener {

    private final HyzenCore plugin;
    private final Map<UUID, Map<String, Long>> stamps = new ConcurrentHashMap<>();

    private volatile boolean enabled = true;
    private volatile long defaultMillis = 5_000L;
    private volatile Map<String, Long> overrides = Map.of();

    public Cooldowns(HyzenCore plugin) {
        this.plugin = plugin;
        reload();
    }

    public void reload() {
        ConfigurationSection section = plugin.getConfig().getConfigurationSection("command-cooldowns");
        if (section == null) {
            plugin.getLogger().warning("No command-cooldowns section in config; command spam is unlimited.");
            enabled = false;
            return;
        }
        enabled = section.getBoolean("enabled", true);
        defaultMillis = Math.max(0, Math.round(section.getDouble("default-seconds", 5) * 1000));

        Map<String, Long> parsed = new HashMap<>();
        ConfigurationSection perCommand = section.getConfigurationSection("overrides");
        if (perCommand != null) {
            for (String key : perCommand.getKeys(false)) {
                parsed.put(key.toLowerCase(Locale.ROOT),
                        Math.max(0, Math.round(perCommand.getDouble(key) * 1000)));
            }
        }
        overrides = Map.copyOf(parsed);
    }

    public long remaining(CommandSender sender, String command) {
        if (!enabled || !(sender instanceof Player player)) {
            return 0;
        }
        String name = command.toLowerCase(Locale.ROOT);
        long window = overrides.getOrDefault(name, defaultMillis);
        if (window <= 0
                || player.hasPermission("hyzen.cooldown.bypass")
                || player.hasPermission("hyzen.cooldown.bypass." + name)) {
            return 0;
        }
        Long last = stamps.getOrDefault(player.getUniqueId(), Map.of()).get(name);
        if (last == null) {
            return 0;
        }
        return Math.max(0, window - (System.currentTimeMillis() - last));
    }

    public void stamp(CommandSender sender, String command) {
        if (!enabled || !(sender instanceof Player player)) {
            return;
        }
        String name = command.toLowerCase(Locale.ROOT);
        if (overrides.getOrDefault(name, defaultMillis) <= 0) {
            return;
        }
        stamps.computeIfAbsent(player.getUniqueId(), id -> new ConcurrentHashMap<>())
                .put(name, System.currentTimeMillis());
    }

    /** Rounded up, so a refusal never reads "0 seconds". */
    public static long toSeconds(long millis) {
        return (millis + 999) / 1000;
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        stamps.remove(event.getPlayer().getUniqueId());
    }
}
