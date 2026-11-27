package com.hyzensmp.core.module.rewards;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.util.List;
import java.util.logging.Logger;

/** Fills the backpack before the hotbar, so a reward never lands in the slot the player is holding. */
final class Delivery {

    private static final int HOTBAR = 9;

    private Delivery() {
    }

    static boolean fits(PlayerInventory inventory, List<ItemStack> stacks) {
        ItemStack[] slots = inventory.getStorageContents();
        for (int i = 0; i < slots.length; i++) {
            slots[i] = slots[i] == null ? null : slots[i].clone();
        }
        for (ItemStack stack : stacks) {
            if (place(slots, stack.clone()) > 0) {
                return false;
            }
        }
        return true;
    }

    /** Anything that no longer fits (the inventory changed since the check) drops at the player's feet. */
    static void give(Player player, List<ItemStack> stacks, Logger log) {
        PlayerInventory inventory = player.getInventory();
        ItemStack[] slots = inventory.getStorageContents();
        Location at = player.getLocation();
        for (ItemStack stack : stacks) {
            int left = place(slots, stack.clone());
            if (left > 0) {
                ItemStack extra = stack.clone();
                extra.setAmount(left);
                if (at.getWorld() != null) {
                    at.getWorld().dropItemNaturally(at, extra);
                } else {
                    log.severe("Rewards: nowhere to put " + extra + " for " + player.getName());
                }
            }
        }
        inventory.setStorageContents(slots);
    }

    private static int place(ItemStack[] slots, ItemStack stack) {
        int left = stack.getAmount();
        int max = stack.getMaxStackSize();
        for (int i = 0; i < slots.length && left > 0; i++) {
            ItemStack existing = slots[i];
            if (existing != null && existing.isSimilar(stack) && existing.getAmount() < max) {
                int move = Math.min(max - existing.getAmount(), left);
                existing.setAmount(existing.getAmount() + move);
                left -= move;
            }
        }
        for (int n = 0; n < slots.length && left > 0; n++) {
            int i = (n + HOTBAR) % slots.length;
            if (slots[i] == null || slots[i].getType().isAir()) {
                ItemStack placed = stack.clone();
                placed.setAmount(Math.min(max, left));
                slots[i] = placed;
                left -= placed.getAmount();
            }
        }
        return left;
    }
}
