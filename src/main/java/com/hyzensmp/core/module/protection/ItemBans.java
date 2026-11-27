package com.hyzensmp.core.module.protection;

import com.hyzensmp.core.HyzenCore;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityPlaceEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Items nobody but {@code hyzen.protection.bypass} may place, break, pick up, drop or use. */
final class ItemBans implements Listener {

    enum Use { PLACE, BREAK, PICKUP, DROP, USE }

    private final ProtectionModule module;
    private final Map<Material, Set<Use>> bans;

    ItemBans(ProtectionModule module, Map<Material, Set<Use>> bans) {
        this.module = module;
        this.bans = bans;
    }

    static Map<Material, Set<Use>> parse(HyzenCore plugin, ConfigurationSection section) {
        Map<Material, Set<Use>> out = new EnumMap<>(Material.class);
        if (section == null) {
            return out;
        }
        for (String key : section.getKeys(false)) {
            Material material = Material.matchMaterial(key);
            if (material == null) {
                plugin.getLogger().warning("Protection: unknown item '" + key + "' in banned-items, skipped.");
                continue;
            }
            Set<Use> uses = EnumSet.noneOf(Use.class);
            for (String raw : section.getStringList(key)) {
                String name = raw.trim().toUpperCase(Locale.ROOT);
                if (name.equals("ALL")) {
                    uses.addAll(EnumSet.allOf(Use.class));
                    continue;
                }
                try {
                    uses.add(Use.valueOf(name));
                } catch (IllegalArgumentException unknown) {
                    plugin.getLogger().warning("Protection: unknown action '" + raw + "' for " + key
                            + ". Use place, break, pickup, drop, use or all.");
                }
            }
            if (!uses.isEmpty()) {
                out.put(material, uses);
            }
        }
        return out;
    }

    int size() {
        return bans.size();
    }

    private boolean banned(Player player, Material type, Use use) {
        Set<Use> uses = bans.get(type);
        return uses != null && uses.contains(use) && !player.hasPermission(ProtectionModule.BYPASS);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        if (banned(event.getPlayer(), event.getItemInHand().getType(), Use.PLACE)) {
            event.setCancelled(true);
            module.notice(event.getPlayer(), "protection-banned-item");
        }
    }

    /** Command block minecarts are entities, so they skip the block place event. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onEntityPlace(EntityPlaceEvent event) {
        Player player = event.getPlayer();
        EquipmentSlot slot = event.getHand();
        if (player == null || slot == null) {
            return;
        }
        ItemStack hand = player.getInventory().getItem(slot);
        if (banned(player, hand.getType(), Use.PLACE)) {
            event.setCancelled(true);
            module.notice(player, "protection-banned-item");
        }
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        if (banned(event.getPlayer(), event.getBlock().getType(), Use.BREAK)) {
            event.setCancelled(true);
            module.notice(event.getPlayer(), "protection-banned-item");
        }
    }

    // Silent: it fires every tick a player stands next to the item.
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player
                && banned(player, event.getItem().getItemStack().getType(), Use.PICKUP)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        if (banned(event.getPlayer(), event.getItemDrop().getItemStack().getType(), Use.DROP)) {
            event.setCancelled(true);
            module.notice(event.getPlayer(), "protection-banned-item");
        }
    }

    /** Not ignoreCancelled: a right click on air arrives already cancelled. */
    @EventHandler(priority = EventPriority.LOW)
    public void onUse(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        Player player = event.getPlayer();
        boolean refused = false;
        ItemStack item = event.getItem();
        if (item != null && banned(player, item.getType(), Use.USE)) {
            event.setUseItemInHand(Event.Result.DENY);
            refused = true;
        }
        Block block = event.getClickedBlock();
        if (block != null && banned(player, block.getType(), Use.USE)) {
            event.setUseInteractedBlock(Event.Result.DENY);
            refused = true;
        }
        if (refused) {
            module.notice(player, "protection-banned-item");
        }
    }
}
