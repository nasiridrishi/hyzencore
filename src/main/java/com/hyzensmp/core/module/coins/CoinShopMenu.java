package com.hyzensmp.core.module.coins;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.coins.CoinSettings.ShopEntry;
import com.hyzensmp.core.util.Schedulers;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import xyz.xenondevs.invui.gui.Gui;
import xyz.xenondevs.invui.gui.Markers;
import xyz.xenondevs.invui.gui.PagedGui;
import xyz.xenondevs.invui.gui.Structure;
import xyz.xenondevs.invui.item.BoundItem;
import xyz.xenondevs.invui.item.Item;
import xyz.xenondevs.invui.item.ItemProvider;
import xyz.xenondevs.invui.item.ItemWrapper;
import xyz.xenondevs.invui.window.Window;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** {@code /hcshop}: the items, then a confirm screen, since one misclick could cost a week of coins. */
final class CoinShopMenu {

    private static final MiniMessage MINI = MiniMessage.miniMessage();
    private static final String EMPTY_ROW = "# # # # # # # # #";
    private static final String CONTENT_ROW = "x x x x x x x x x";
    private static final String NAV_ROW = "# # < # $ # > # C";

    private final HyzenCore plugin;
    private final CoinsModule coins;

    CoinShopMenu(HyzenCore plugin, CoinsModule coins) {
        this.plugin = plugin;
        this.coins = coins;
    }

    void open(Player player) {
        CoinSettings s = coins.settings();
        if (s.shop().isEmpty()) {
            plugin.messages().send(player, "coins-shop-empty");
            return;
        }
        List<Item> icons = new ArrayList<>(s.shop().size());
        for (ShopEntry entry : s.shop()) {
            icons.add(Item.builder()
                    .setItemProvider(viewer -> icon(viewer, entry))
                    .addClickHandler(click -> {
                        Player clicker = click.player();
                        Schedulers.entity(plugin, clicker, () -> confirm(clicker, entry), () -> { });
                    })
                    .build());
        }
        int contentRows = Math.max(1, Math.min(5, (icons.size() + 8) / 9));
        List<String> pattern = new ArrayList<>();
        if (contentRows == 1) {
            pattern.add(EMPTY_ROW);
        }
        for (int i = 0; i < contentRows; i++) {
            pattern.add(CONTENT_ROW);
        }
        pattern.add(NAV_ROW);
        Structure structure = new Structure(pattern.toArray(String[]::new))
                .addIngredient('x', Markers.CONTENT_LIST_SLOT_HORIZONTAL)
                .addIngredient('#', Item.EMPTY)
                .addIngredient('<', pageButton(-1))
                .addIngredient('>', pageButton(1))
                .addIngredient('$', Item.builder().setItemProvider(this::balance).build())
                .addIngredient('C', button(Material.BARRIER, "<red>Close", Player::closeInventory));
        Window.builder()
                .setUpperGui(PagedGui.ofItems(structure, icons))
                .setTitle(line(s.shopTitle()))
                .setViewer(player)
                .build()
                .open();
    }

    private void confirm(Player player, ShopEntry entry) {
        // Two quick clicks both queue before the shop reopens, so one confirm screen buys once.
        boolean[] used = {false};
        Structure structure = new Structure(EMPTY_ROW, "# # Y # I # N # #", EMPTY_ROW)
                .addIngredient('#', Item.EMPTY)
                .addIngredient('I', Item.simple(new ItemWrapper(preview(entry))))
                .addIngredient('Y', button(Material.LIME_STAINED_GLASS_PANE,
                        "<green>Buy " + CoinsModule.label(entry) + "\n<gray>for <aqua>" + coins.format(entry.price()),
                        buyer -> {
                            if (used[0]) {
                                return;
                            }
                            used[0] = true;
                            coins.buy(buyer, entry);
                            open(buyer);
                        }))
                .addIngredient('N', button(Material.RED_STAINED_GLASS_PANE, "<red>Cancel", this::open));
        Window.builder()
                .setUpperGui(Gui.of(structure))
                .setTitle(line(coins.settings().shopTitle()))
                .setViewer(player)
                .build()
                .open();
    }

    private ItemProvider icon(Player viewer, ShopEntry entry) {
        ItemStack stack = preview(entry);
        ItemMeta meta = stack.getItemMeta();
        boolean affordable = coins.balance(viewer.getUniqueId()) >= entry.price();
        List<Component> lore = new ArrayList<>();
        lore.add(line("<gray>Price: " + (affordable ? "<aqua>" : "<red>") + coins.format(entry.price())));
        String per = CoinsModule.per(entry);
        if (entry.limit() > 0) {
            lore.add(line("<gray>Limit: <white>" + entry.limit() + "</white> per player" + per));
        }
        if (entry.stock() > 0) {
            lore.add(line("<gray>Stock: <white>" + entry.stock() + "</white> for the whole server" + per));
        }
        lore.add(Component.empty());
        lore.add(line(affordable ? "<yellow>Click to buy" : "<red>Not enough coins yet"));
        meta.lore(lore);
        stack.setItemMeta(meta);
        return new ItemWrapper(stack);
    }

    private ItemStack preview(ShopEntry entry) {
        ItemStack stack = entry.stack();
        stack.setAmount(Math.min(entry.amount(), stack.getMaxStackSize()));
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(entry.name() != null ? line(entry.name())
                : Component.translatable(entry.material().translationKey()).color(NamedTextColor.WHITE)
                        .decoration(TextDecoration.ITALIC, false)
                        .append(Component.text(entry.amount() > 1 ? " x" + entry.amount() : "", NamedTextColor.GRAY)));
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        stack.setItemMeta(meta);
        return stack;
    }

    private ItemProvider balance(Player viewer) {
        return icon(Material.SUNFLOWER, "<aqua>You have " + coins.format(coins.balance(viewer.getUniqueId())),
                "<gray>Earned by playing, faster when active.", "<gray>/hc shows your current rate.");
    }

    private Item button(Material material, String nameAndLore, Consumer<Player> action) {
        String[] parts = nameAndLore.split("\n");
        String[] lore = new String[parts.length - 1];
        System.arraycopy(parts, 1, lore, 0, lore.length);
        return Item.builder()
                .setItemProvider(icon(material, parts[0], lore))
                .addClickHandler(click -> {
                    // Opening or closing a window from inside a click handler must not happen inline.
                    Player player = click.player();
                    Schedulers.entity(plugin, player, () -> action.accept(player), () -> { });
                })
                .build();
    }

    /** Bound to the gui so InvUI re-renders it on page change and the arrow can hide at either end. */
    private static Item pageButton(int step) {
        String name = step > 0 ? "<yellow>Next page" : "<yellow>Previous page";
        return BoundItem.pagedBuilder()
                .setItemProvider((player, gui) -> hasPage(gui, step) ? icon(Material.ARROW, name) : ItemProvider.EMPTY)
                .addClickHandler((item, gui, click) -> {
                    if (hasPage(gui, step)) {
                        gui.setPage(gui.getPage() + step);
                    }
                })
                .build();
    }

    private static boolean hasPage(PagedGui<?> gui, int step) {
        int target = gui.getPage() + step;
        return target >= 0 && target < gui.getPageCount();
    }

    private static ItemProvider icon(Material material, String name, String... lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(line(name));
        List<Component> lines = new ArrayList<>();
        for (String text : lore) {
            lines.add(line(text));
        }
        meta.lore(lines);
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        stack.setItemMeta(meta);
        return new ItemWrapper(stack);
    }

    static Component line(String miniMessage) {
        return MINI.deserialize(miniMessage).decoration(TextDecoration.ITALIC, false);
    }
}
