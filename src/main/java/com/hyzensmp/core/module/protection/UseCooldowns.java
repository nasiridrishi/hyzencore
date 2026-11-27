package com.hyzensmp.core.module.protection;

import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Schedulers;
import io.papermc.paper.event.player.PlayerItemCooldownEvent;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.EnderSignal;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Longer vanilla item cooldowns, so the client shows the overlay and the server refuses the use. */
final class UseCooldowns implements Listener {

    // The eye spawns at the thrower's exact x and z.
    private static final double EYE_OFFSET = 0.01;

    private final HyzenCore plugin;
    private final Map<Material, Integer> ticks;
    private final Map<UUID, Map<Material, Long>> until = new ConcurrentHashMap<>();
    private final ThreadLocal<Boolean> restoring = ThreadLocal.withInitial(() -> false);

    UseCooldowns(HyzenCore plugin, Map<Material, Integer> ticks) {
        this.plugin = plugin;
        this.ticks = ticks;
    }

    static Map<Material, Integer> parse(HyzenCore plugin, ConfigurationSection section) {
        Map<Material, Integer> out = new EnumMap<>(Material.class);
        if (section == null) {
            return out;
        }
        for (String key : section.getKeys(false)) {
            Material material = Material.matchMaterial(key);
            double seconds = section.getDouble(key, 0);
            if (material == null || !material.isItem()) {
                plugin.getLogger().warning("Protection: unknown item '" + key + "' in item-cooldowns, skipped.");
            } else if (seconds > 0) {
                out.put(material, (int) Math.round(seconds * 20));
            }
        }
        return out;
    }

    int size() {
        return ticks.size();
    }

    // Vanilla applies use_cooldown after the use returns, so a cooldown set from the launch event gets overwritten.
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onCooldown(PlayerItemCooldownEvent event) {
        Integer configured = ticks.get(event.getType());
        if (configured != null && !restoring.get() && event.getCooldown() < configured) {
            event.setCooldown(configured);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCooldownApplied(PlayerItemCooldownEvent event) {
        if (ticks.containsKey(event.getType())) {
            until.computeIfAbsent(event.getPlayer().getUniqueId(), id -> new ConcurrentHashMap<>())
                    .put(event.getType(), System.currentTimeMillis() + event.getCooldown() * 50L);
        }
    }

    // Eyes have no vanilla cooldown; starting it on the throw, not the click, keeps end portal frames fillable.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEyeThrown(EntitySpawnEvent event) {
        if (!(event.getEntity() instanceof EnderSignal eye)) {
            return;
        }
        Integer configured = ticks.get(Material.ENDER_EYE);
        if (configured == null) {
            return;
        }
        Location at = eye.getLocation();
        for (Player player : at.getNearbyPlayers(2.0)) {
            Location feet = player.getLocation();
            if (Math.abs(feet.getX() - at.getX()) < EYE_OFFSET && Math.abs(feet.getZ() - at.getZ()) < EYE_OFFSET) {
                player.setCooldown(Material.ENDER_EYE, configured);
                return;
            }
        }
    }

    // Vanilla keeps item cooldowns on the player object only, so a relog or a death would clear them.

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        Schedulers.entityLater(plugin, player, () -> restore(player), () -> { }, 1L);
    }

    @EventHandler
    public void onRespawn(PlayerPostRespawnEvent event) {
        restore(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Map<Material, Long> mine = until.get(event.getPlayer().getUniqueId());
        if (mine != null) {
            long now = System.currentTimeMillis();
            mine.values().removeIf(at -> at <= now);
            if (mine.isEmpty()) {
                until.remove(event.getPlayer().getUniqueId());
            }
        }
    }

    private void restore(Player player) {
        Map<Material, Long> mine = until.get(player.getUniqueId());
        if (mine == null) {
            return;
        }
        long now = System.currentTimeMillis();
        mine.values().removeIf(at -> at <= now);
        if (mine.isEmpty()) {
            until.remove(player.getUniqueId());
            return;
        }
        restoring.set(true);
        try {
            mine.forEach((material, at) -> player.setCooldown(material, (int) ((at - now + 49) / 50)));
        } finally {
            restoring.set(false);
        }
    }
}
