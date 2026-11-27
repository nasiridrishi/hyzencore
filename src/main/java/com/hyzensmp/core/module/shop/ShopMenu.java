package com.hyzensmp.core.module.shop;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.economy.EconomyService;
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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** InvUI forbids sharing a Gui or Item between viewers, so every open rebuilds for that player. */
final class ShopMenu {

    private static final MiniMessage MINI = MiniMessage.miniMessage();

    static final int HUB_SIZE = 27;
    private static final String EMPTY_ROW = "# # # # # # # # #";
    private static final String CONTENT_ROW = "x x x x x x x x x";
    private static final String NAV_ROW = "B # < # C # > # #";

    private final HyzenCore plugin;
    private final ShopModule module;
    private final List<ShopCategory> categories;
    private final EconomyService economy;
    private final Component title;

    ShopMenu(HyzenCore plugin, ShopModule module, List<ShopCategory> categories, EconomyService economy,
             String titleMiniMessage) {
        this.plugin = plugin;
        this.module = module;
        this.categories = categories;
        this.economy = economy;
        this.title = line(titleMiniMessage);
    }

    void openHub(Player player) {
        char[] cells = new char[HUB_SIZE];
        Arrays.fill(cells, '#');
        List<Item> buttons = new ArrayList<>(categories.size());
        for (int i = 0; i < categories.size(); i++) {
            cells[categories.get(i).slot()] = (char) ('a' + i);
            buttons.add(categoryButton(categories.get(i)));
        }
        String[] rows = new String[HUB_SIZE / 9];
        for (int r = 0; r < rows.length; r++) {
            StringBuilder row = new StringBuilder();
            for (int c = 0; c < 9; c++) {
                row.append(c == 0 ? "" : " ").append(cells[r * 9 + c]);
            }
            rows[r] = row.toString();
        }
        Structure structure = new Structure(rows).addIngredient('#', Item.EMPTY);
        for (int i = 0; i < buttons.size(); i++) {
            structure.addIngredient((char) ('a' + i), buttons.get(i));
        }
        Window.builder()
                .setUpperGui(Gui.of(structure))
                .setTitle(title)
                .setViewer(player)
                .build()
                .open();
    }

    void openCategory(Player player, ShopCategory category) {
        List<Item> icons = new ArrayList<>(category.items().size());
        for (ShopItem item : category.items()) {
            icons.add(icon(item));
        }
        Window.builder()
                .setUpperGui(PagedGui.ofItems(categoryStructure(category.items().size()), icons))
                .setTitle(line(category.title()))
                .setViewer(player)
                .build()
                .open();
    }

    private Item categoryButton(ShopCategory category) {
        return Item.builder()
                .setItemProvider(button(category.icon(), category.title()
                        + "\n<gray>" + category.items().size() + " items\n<yellow>Click to open"))
                .addClickHandler(click -> {
                    Player player = click.player();
                    // Opening a window from inside a click handler must not happen inline.
                    Schedulers.entity(plugin, player, () -> openCategory(player, category), () -> { });
                })
                .build();
    }

    /** A short category gets a blank top row so it sits mid-window, like the hub. */
    private Structure categoryStructure(int itemCount) {
        int contentRows = Math.max(1, Math.min(5, (itemCount + 8) / 9));
        List<String> pattern = new ArrayList<>();
        if (contentRows == 1) {
            pattern.add(EMPTY_ROW);
        }
        for (int i = 0; i < contentRows; i++) {
            pattern.add(CONTENT_ROW);
        }
        pattern.add(NAV_ROW);
        return new Structure(pattern.toArray(String[]::new))
                .addIngredient('x', Markers.CONTENT_LIST_SLOT_HORIZONTAL)
                .addIngredient('#', Item.EMPTY)
                .addIngredient('<', pageButton(-1))
                .addIngredient('>', pageButton(1))
                .addIngredient('B', backButton())
                .addIngredient('C', closeButton());
    }

    /** Bound to the gui so InvUI re-renders it on page change and the arrow can hide at either end. */
    static Item pageButton(int step) {
        String name = step > 0 ? "<yellow>Next page" : "<yellow>Previous page";
        return BoundItem.pagedBuilder()
                .setItemProvider((player, gui) ->
                        hasPage(gui, step) ? button(Material.ARROW, name) : ItemProvider.EMPTY)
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

    private Item backButton() {
        return Item.builder()
                .setItemProvider(button(Material.RED_STAINED_GLASS_PANE, "<red>Back"))
                .addClickHandler(click -> {
                    Player player = click.player();
                    Schedulers.entity(plugin, player, () -> openHub(player), () -> { });
                })
                .build();
    }

    private Item closeButton() {
        return Item.builder()
                .setItemProvider(button(Material.BARRIER, "<red>Close"))
                .addClickHandler(click -> {
                    // Closing inside a click event is not safe; defer to the player's thread.
                    Player player = click.player();
                    Schedulers.entity(plugin, player, player::closeInventory, () -> { });
                })
                .build();
    }

    private Item icon(ShopItem item) {
        return Item.builder()
                .setItemProvider(new ItemWrapper(iconStack(item)))
                .addClickHandler(click -> {
                    Player player = click.player();
                    switch (click.clickType()) {
                        case LEFT -> module.buy(player, item, item.amount());
                        case SHIFT_LEFT -> module.buy(player, item, item.material().getMaxStackSize());
                        case RIGHT -> module.sellCount(player, item.material(), 1, SellLedger.Source.SHOP);
                        case SHIFT_RIGHT -> module.sellCount(player, item.material(), Integer.MAX_VALUE, SellLedger.Source.SHOP);
                        default -> { }
                    }
                })
                .build();
    }

    private ItemStack iconStack(ShopItem item) {
        ItemStack stack = new ItemStack(item.material(), Math.min(item.amount(), item.material().getMaxStackSize()));
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.translatable(item.material().translationKey())
                .color(NamedTextColor.WHITE)
                .decoration(TextDecoration.ITALIC, false));

        List<Component> lore = new ArrayList<>();
        if (item.canBuy()) {
            BigDecimal bundle = item.buyPrice().multiply(BigDecimal.valueOf(item.amount()));
            lore.add(line("<gray>Left-click: <green>buy " + item.amount() + " <gray>for <gold>" + economy.format(bundle)));
            if (item.material().getMaxStackSize() > item.amount()) {
                lore.add(line("<gray>Shift-left: <green>buy a stack"));
            }
        }
        if (item.canSell()) {
            lore.add(line("<gray>Right-click: <red>sell 1 <gray>for <gold>" + economy.format(item.sellPrice())));
            lore.add(line("<gray>Shift-right: <red>sell all of this"));
        }
        meta.lore(lore);
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        stack.setItemMeta(meta);
        return stack;
    }

    static ItemProvider button(Material material, String nameAndLore) {
        String[] parts = nameAndLore.split("\n");
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(line(parts[0]));
        if (parts.length > 1) {
            List<Component> lore = new ArrayList<>();
            for (int i = 1; i < parts.length; i++) {
                lore.add(line(parts[i]));
            }
            meta.lore(lore);
        }
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        stack.setItemMeta(meta);
        return new ItemWrapper(stack);
    }

    static Component line(String miniMessage) {
        return MINI.deserialize(miniMessage).decoration(TextDecoration.ITALIC, false);
    }
}
