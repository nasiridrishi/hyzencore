package com.hyzensmp.core.module.protection;

import com.hyzensmp.core.util.Messages;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityPlaceEvent;
import org.bukkit.event.vehicle.VehicleCreateEvent;

import java.util.EnumMap;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Refuses a new minecart, boat or armour stand in a chunk that already holds its cap; existing ones stay. */
final class EntityCaps implements Listener {

    enum Kind {
        MINECARTS("minecarts", 32),
        BOATS("boats", 16),
        ARMOR_STANDS("armor-stands", 32);

        final String key;
        final int fallback;

        Kind(String key, int fallback) {
            this.key = key;
            this.fallback = fallback;
        }

        static Kind of(Entity entity) {
            if (entity instanceof Minecart) {
                return MINECARTS;
            }
            if (entity instanceof Boat) {
                return BOATS;
            }
            return entity instanceof ArmorStand ? ARMOR_STANDS : null;
        }

        boolean matches(Entity entity) {
            return of(entity) == this;
        }
    }

    private final ProtectionModule module;
    private final Map<Kind, Integer> caps;
    private final Set<UUID> bypassed = ConcurrentHashMap.newKeySet();

    EntityCaps(ProtectionModule module, Map<Kind, Integer> caps) {
        this.module = module;
        this.caps = caps;
    }

    /** A cap of 0 or below turns that kind off. */
    static Map<Kind, Integer> parse(ConfigurationSection section) {
        Map<Kind, Integer> out = new EnumMap<>(Kind.class);
        for (Kind kind : Kind.values()) {
            int cap = section == null ? kind.fallback : section.getInt(kind.key, kind.fallback);
            if (cap > 0) {
                out.put(kind, cap);
            }
        }
        return out;
    }

    String describe() {
        if (caps.isEmpty()) {
            return "off";
        }
        StringJoiner out = new StringJoiner(", ", "(", ")");
        caps.forEach((kind, cap) -> out.add(kind.key + " " + cap));
        return out.toString();
    }

    /** The cap the chunk at {@code entity} has reached, or 0 if there is room. The entity is not in the world yet. */
    private int reached(Entity entity) {
        Kind kind = Kind.of(entity);
        Integer cap = kind == null ? null : caps.get(kind);
        if (cap == null) {
            return 0;
        }
        Location at = entity.getLocation();
        Chunk chunk = at.getWorld().getChunkAt(at.getBlockX() >> 4, at.getBlockZ() >> 4);
        int count = 0;
        for (Entity other : chunk.getEntities()) {
            if (kind.matches(other) && ++count >= cap) {
                return cap;
            }
        }
        return 0;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlace(EntityPlaceEvent event) {
        Player player = event.getPlayer();
        if (player != null && player.hasPermission(ProtectionModule.BYPASS)) {
            // The spawn event that follows has no player, so it must be told to let this one through.
            bypassed.add(event.getEntity().getUniqueId());
            return;
        }
        int cap = reached(event.getEntity());
        if (cap == 0) {
            return;
        }
        event.setCancelled(true);
        if (player != null) {
            module.notice(player, "protection-entity-cap",
                    Messages.placeholder("limit", String.valueOf(cap)),
                    Messages.placeholder("kind", Kind.of(event.getEntity()).key.replace('-', ' ')));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlaceRefused(EntityPlaceEvent event) {
        if (event.isCancelled()) {
            bypassed.remove(event.getEntity().getUniqueId());
        }
    }

    /** Dispensers and plugins: anything a player placed already passed {@link #onPlace}. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onVehicle(VehicleCreateEvent event) {
        if (!bypassed.remove(event.getVehicle().getUniqueId()) && reached(event.getVehicle()) > 0) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onArmorStand(CreatureSpawnEvent event) {
        if (!(event.getEntity() instanceof ArmorStand)) {
            return;
        }
        switch (event.getSpawnReason()) {
            case COMMAND, CUSTOM -> {
                return;
            }
            default -> { }
        }
        if (!bypassed.remove(event.getEntity().getUniqueId()) && reached(event.getEntity()) > 0) {
            event.setCancelled(true);
        }
    }
}
