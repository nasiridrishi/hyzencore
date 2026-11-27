package com.hyzensmp.core.module.shop;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.jspecify.annotations.NonNull;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Every path out (sale, close, quit, death, disable) empties a slot as it moves it, so nothing leaves twice. */
final class SellWindow implements InventoryHolder {

    static final int SIZE = 54;
    static final int CONTENT = 45;
    static final int CANCEL_SLOT = 48;
    static final int SUMMARY_SLOT = 49;
    static final int CONFIRM_SLOT = 50;
    private static final int SUMMARY_LINES = 12;

    private final HyzenCore plugin;
    private final ShopModule shop;
    private final EconomyService economy;
    private final Player player;
    private final Inventory inventory;
    private boolean closed;
    private boolean renderQueued;

    SellWindow(HyzenCore plugin, ShopModule shop, EconomyService economy, Player player, Component title) {
        this.plugin = plugin;
        this.shop = shop;
        this.economy = economy;
        this.player = player;
        this.inventory = Bukkit.createInventory(this, SIZE, title);
        ItemStack filler = button(Material.GRAY_STAINED_GLASS_PANE, " ");
        for (int slot = CONTENT; slot < SIZE; slot++) {
            inventory.setItem(slot, filler);
        }
        inventory.setItem(CANCEL_SLOT, button(Material.BARRIER, "<red>Cancel\n<gray>Close and get your items back"));
        render();
    }

    @Override
    public @NonNull Inventory getInventory() {
        return inventory;
    }

    Player player() {
        return player;
    }

    boolean closed() {
        return closed;
    }

    boolean isButton(ItemStack stack) {
        if (stack == null || stack.getType().isAir()) {
            return false;
        }
        for (int slot = CONTENT; slot < SIZE; slot++) {
            if (stack.isSimilar(inventory.getItem(slot))) {
                return true;
            }
        }
        return false;
    }

    // --- changes ---

    void changed() {
        if (renderQueued || closed) {
            return;
        }
        renderQueued = true;
        Schedulers.entity(plugin, player, () -> {
            renderQueued = false;
            render();
        }, () -> renderQueued = false);
    }

    /** Done by hand so a shift-click can never merge into a button slot. */
    void shiftIn(Inventory from, int slot) {
        ItemStack moving = from.getItem(slot);
        if (moving == null || moving.getType().isAir()) {
            return;
        }
        if (shop.sellPrice(moving.getType()) == null) {
            plugin.messages().send(player, "shop-not-sellable", Messages.placeholder("item", ShopModule.name(moving.getType())));
            return;
        }
        from.setItem(slot, addToContent(moving.clone()));
    }

    private ItemStack addToContent(ItemStack stack) {
        int remaining = stack.getAmount();
        int max = stack.getMaxStackSize();
        for (int slot = 0; slot < CONTENT && remaining > 0; slot++) {
            ItemStack existing = inventory.getItem(slot);
            if (existing != null && existing.isSimilar(stack) && existing.getAmount() < max) {
                int move = Math.min(max - existing.getAmount(), remaining);
                existing.setAmount(existing.getAmount() + move);
                inventory.setItem(slot, existing);
                remaining -= move;
            }
        }
        for (int slot = 0; slot < CONTENT && remaining > 0; slot++) {
            ItemStack existing = inventory.getItem(slot);
            if (existing == null || existing.getType().isAir()) {
                ItemStack placed = stack.clone();
                placed.setAmount(Math.min(max, remaining));
                inventory.setItem(slot, placed);
                remaining -= placed.getAmount();
            }
        }
        if (remaining <= 0) {
            return null;
        }
        ItemStack left = stack.clone();
        left.setAmount(remaining);
        return left;
    }

    // --- selling ---

    /** Takes every sellable stack, then pays; a refused payment puts each stack back in its own slot. */
    void confirm() {
        if (closed) {
            return;
        }
        if (!economy.ready()) {
            plugin.messages().send(player, "economy-not-ready");
            return;
        }
        Map<Integer, ItemStack> taken = new LinkedHashMap<>();
        Map<Material, Integer> counts = new LinkedHashMap<>();
        for (int slot = 0; slot < CONTENT; slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (stack == null || stack.getType().isAir() || shop.sellPrice(stack.getType()) == null) {
                continue;
            }
            taken.put(slot, stack.clone());
            counts.merge(stack.getType(), stack.getAmount(), Integer::sum);
            inventory.setItem(slot, null);
        }
        if (taken.isEmpty()) {
            plugin.messages().send(player, "sell-gui-nothing");
            render();
            return;
        }
        List<SellLedger.Line> lines = new ArrayList<>(counts.size());
        counts.forEach((material, count) -> lines.add(new SellLedger.Line(material, count, shop.sellPrice(material))));
        BigDecimal total = shop.pay(player, lines, SellLedger.Source.GUI);
        if (total == null) {
            taken.forEach(inventory::setItem);
            plugin.messages().send(player, "economy-unavailable");
        } else {
            plugin.messages().send(player, "sell-gui-sold",
                    Messages.placeholder("count", ShopModule.items(lines.stream().mapToInt(SellLedger.Line::quantity).sum())),
                    Messages.placeholder("total", economy.format(total)));
        }
        render();
    }

    // --- giving back ---

    void close() {
        if (closed) {
            return;
        }
        closed = true;
        List<ItemStack> items = takeAll();
        if (items.isEmpty()) {
            return;
        }
        giveBack(items);
        plugin.messages().send(player, "sell-gui-returned");
    }

    List<ItemStack> takeAll() {
        List<ItemStack> items = new ArrayList<>();
        for (int slot = 0; slot < CONTENT; slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (stack != null && !stack.getType().isAir()) {
                items.add(stack.clone());
            }
            inventory.setItem(slot, null);
        }
        return items;
    }

    /** Into the inventory, the rest at their feet. A dead player gets it all at their feet. */
    void giveBack(List<ItemStack> items) {
        Location at = player.getLocation();
        boolean dropped = false;
        for (ItemStack stack : items) {
            List<ItemStack> left = new ArrayList<>();
            if (player.isDead()) {
                left.add(stack);
            } else {
                left.addAll(player.getInventory().addItem(stack).values());
            }
            for (ItemStack extra : left) {
                if (at.getWorld() != null) {
                    at.getWorld().dropItemNaturally(at, extra);
                    dropped = true;
                } else {
                    plugin.getLogger().severe("Sell window: nowhere to put " + extra + " for " + player.getName());
                }
            }
        }
        if (dropped) {
            plugin.messages().send(player, "shop-inventory-full");
        }
    }

    // --- display ---

    private void render() {
        if (closed) {
            return;
        }
        returnUnsellable();
        Map<Material, Integer> sellable = new LinkedHashMap<>();
        Map<Material, Integer> stuck = new LinkedHashMap<>();
        for (int slot = 0; slot < CONTENT; slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (stack == null || stack.getType().isAir()) {
                continue;
            }
            (shop.sellPrice(stack.getType()) == null ? stuck : sellable).merge(stack.getType(), stack.getAmount(), Integer::sum);
        }
        List<SellLedger.Line> lines = new ArrayList<>();
        sellable.forEach((material, count) -> lines.add(new SellLedger.Line(material, count, shop.sellPrice(material))));
        lines.sort((a, b) -> b.total().compareTo(a.total()));
        BigDecimal total = SellLedger.total(lines);

        StringBuilder summary = new StringBuilder("<gold>Total: " + economy.format(total));
        if (lines.isEmpty()) {
            summary.append("\n<gray>Put items in to see what they are worth");
        }
        int shown = 0;
        for (SellLedger.Line line : lines) {
            if (shown++ == SUMMARY_LINES) {
                summary.append("\n<gray>and ").append(lines.size() - SUMMARY_LINES).append(" more");
                break;
            }
            summary.append("\n<white>").append(line.quantity()).append("x ").append(ShopModule.title(line.material()))
                    .append("<gray>: <gold>").append(economy.format(line.total()))
                    .append(" <gray>(").append(economy.format(line.unitPrice())).append(" each)");
        }
        if (!stuck.isEmpty()) {
            summary.append("\n<red>Can't be sold, returned when you close:");
            stuck.forEach((material, count) -> summary.append("\n<red>").append(count).append("x ").append(ShopModule.title(material)));
        }
        inventory.setItem(SUMMARY_SLOT, button(Material.GOLD_INGOT, summary.toString()));

        int count = lines.stream().mapToInt(SellLedger.Line::quantity).sum();
        inventory.setItem(CONFIRM_SLOT, lines.isEmpty()
                ? button(Material.GRAY_DYE, "<gray>Nothing to sell\n<gray>Put sellable items in first")
                : button(Material.LIME_DYE, "<green>Sell for " + economy.format(total)
                        + "\n<gray>Sells the " + count + " items above\n<yellow>Click to sell"));
    }

    private void returnUnsellable() {
        List<Material> returned = new ArrayList<>();
        for (int slot = 0; slot < CONTENT; slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (stack == null || stack.getType().isAir() || shop.sellPrice(stack.getType()) != null || player.isDead()) {
                continue;
            }
            Map<Integer, ItemStack> left = player.getInventory().addItem(stack.clone());
            ItemStack kept = left.isEmpty() ? null : left.values().iterator().next();
            inventory.setItem(slot, kept);
            if ((kept == null || kept.getAmount() < stack.getAmount()) && !returned.contains(stack.getType())) {
                returned.add(stack.getType());
            }
        }
        for (Material material : returned) {
            plugin.messages().send(player, "sell-gui-refused", Messages.placeholder("item", ShopModule.name(material)));
        }
    }

    private static ItemStack button(Material material, String nameAndLore) {
        String[] parts = nameAndLore.split("\n");
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(ShopMenu.line(parts[0]));
        List<Component> lore = new ArrayList<>(parts.length);
        for (int i = 1; i < parts.length; i++) {
            lore.add(ShopMenu.line(parts[i]));
        }
        meta.lore(lore);
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        stack.setItemMeta(meta);
        return stack;
    }
}
