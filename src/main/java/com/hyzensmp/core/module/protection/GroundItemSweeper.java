package com.hyzensmp.core.module.protection;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Clears the oldest ground items in a chunk holding more than the cap, after warning the players there. */
final class GroundItemSweeper {

    private static final String STAFF_ALERTS = "hyzen.staff.alerts";
    private static final double PICKUP_RANGE = 2.0;
    private static final int NOTIFY_CHUNKS = 1;

    private final HyzenCore plugin;
    private final int cap;
    private final int checkSeconds;
    private final int warningSeconds;
    private final Set<String> pending = ConcurrentHashMap.newKeySet();

    private GroundItemSweeper(HyzenCore plugin, int cap, int checkSeconds, int warningSeconds) {
        this.plugin = plugin;
        this.cap = cap;
        this.checkSeconds = checkSeconds;
        this.warningSeconds = warningSeconds;
    }

    /** Null when switched off, or on Folia, where the global thread may not walk a world's entities. */
    static GroundItemSweeper from(HyzenCore plugin, ConfigurationSection section) {
        if (section == null || !section.getBoolean("enabled", true)) {
            return null;
        }
        int cap = section.getInt("max-per-chunk", 300);
        if (cap <= 0) {
            return null;
        }
        if (folia()) {
            plugin.getLogger().warning("Protection: the ground-item clear does not run on Folia; entity caps still apply.");
            return null;
        }
        return new GroundItemSweeper(plugin, cap,
                Math.max(5, section.getInt("check-seconds", 60)), Math.max(0, section.getInt("warning-seconds", 15)));
    }

    private static boolean folia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (ClassNotFoundException paper) {
            return false;
        }
    }

    String describe() {
        return "ground-item clear above " + cap + " per chunk";
    }

    void start() {
        long period = checkSeconds * 20L;
        Schedulers.globalTimer(plugin, this::check, period, period);
    }

    private void check() {
        for (World world : Bukkit.getWorlds()) {
            Map<Long, Integer> counts = new HashMap<>();
            for (Item item : world.getEntitiesByClass(Item.class)) {
                Location at = item.getLocation();
                counts.merge(Chunk.getChunkKey(at.getBlockX() >> 4, at.getBlockZ() >> 4), 1, Integer::sum);
            }
            counts.forEach((key, count) -> {
                if (count > cap && pending.add(world.getUID() + ":" + key)) {
                    warn(world, (int) (long) key, (int) (key >> 32), count);
                }
            });
        }
    }

    private void warn(World world, int chunkX, int chunkZ, int count) {
        String where = where(world, chunkX, chunkZ);
        plugin.getLogger().info("Protection: " + count + " ground items in chunk " + where + "; clearing extras in "
                + warningSeconds + "s.");
        for (Player player : near(world, chunkX, chunkZ)) {
            plugin.messages().send(player, "protection-ground-warning",
                    Messages.placeholder("seconds", String.valueOf(warningSeconds)));
        }
        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (staff.hasPermission(STAFF_ALERTS)) {
                plugin.messages().send(staff, "protection-ground-staff",
                        Messages.placeholder("count", String.valueOf(count)),
                        Messages.placeholder("where", where));
            }
        }
        Schedulers.globalLater(plugin, () -> clear(world, chunkX, chunkZ), warningSeconds * 20L);
    }

    private void clear(World world, int chunkX, int chunkZ) {
        pending.remove(world.getUID() + ":" + Chunk.getChunkKey(chunkX, chunkZ));
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            return;
        }
        List<Item> items = new ArrayList<>();
        for (Entity entity : world.getChunkAt(chunkX, chunkZ).getEntities()) {
            if (entity instanceof Item item && item.isValid()) {
                items.add(item);
            }
        }
        int excess = items.size() - cap;
        if (excess <= 0) {
            return;
        }
        items.sort(Comparator.comparingInt(Item::getTicksLived).reversed());
        int removed = 0;
        for (Item item : items) {
            if (removed >= excess) {
                break;
            }
            if (clearable(item)) {
                item.remove();
                removed++;
            }
        }
        if (removed == 0) {
            return;
        }
        plugin.getLogger().info("Protection: cleared " + removed + " ground items in chunk " + where(world, chunkX, chunkZ) + ".");
        for (Player player : near(world, chunkX, chunkZ)) {
            plugin.messages().send(player, "protection-ground-cleared",
                    Messages.placeholder("count", String.valueOf(removed)));
        }
    }

    private static boolean clearable(Item item) {
        if (item.customName() != null || item.isUnlimitedLifetime()) {
            return false;
        }
        ItemStack stack = item.getItemStack();
        if (stack.hasItemMeta() && stack.getItemMeta().hasCustomName()) {
            return false;
        }
        return item.getLocation().getNearbyPlayers(PICKUP_RANGE).isEmpty();
    }

    private static List<Player> near(World world, int chunkX, int chunkZ) {
        List<Player> out = new ArrayList<>();
        for (Player player : world.getPlayers()) {
            Location at = player.getLocation();
            if (Math.abs((at.getBlockX() >> 4) - chunkX) <= NOTIFY_CHUNKS && Math.abs((at.getBlockZ() >> 4) - chunkZ) <= NOTIFY_CHUNKS) {
                out.add(player);
            }
        }
        return out;
    }

    private static String where(World world, int chunkX, int chunkZ) {
        return world.getName() + " " + (chunkX * 16 + 8) + " " + (chunkZ * 16 + 8);
    }
}
