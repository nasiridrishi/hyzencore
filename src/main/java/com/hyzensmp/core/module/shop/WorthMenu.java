package com.hyzensmp.core.module.shop;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import xyz.xenondevs.invui.gui.Markers;
import xyz.xenondevs.invui.gui.PagedGui;
import xyz.xenondevs.invui.gui.Structure;
import xyz.xenondevs.invui.item.Item;
import xyz.xenondevs.invui.window.Window;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** {@code /worth list}: every sellable item and its price, read-only. */
final class WorthMenu {

    static final String CONTENT_ROW = "x x x x x x x x x";
    static final String NAV_ROW = "# # < # C # > # #";

    private final HyzenCore plugin;
    private final ShopModule shop;
    private final EconomyService economy;
    private final Player player;
    private final String title;

    WorthMenu(HyzenCore plugin, ShopModule shop, EconomyService economy, Player player, String title) {
        this.plugin = plugin;
        this.shop = shop;
        this.economy = economy;
        this.player = player;
        this.title = title;
    }

    void open() {
        List<Item> icons = new ArrayList<>();
        for (ShopItem item : shop.sellableItems()) {
            Material material = item.material();
            BigDecimal each = item.sellPrice();
            int size = material.getMaxStackSize();
            icons.add(Item.simple(ShopMenu.button(material, "<white>" + ShopModule.title(material)
                    + "\n<gray>Sells for <gold>" + economy.format(each) + " <gray>each"
                    + "\n<gold>" + economy.format(each.multiply(BigDecimal.valueOf(size))) + " <gray>per stack of " + size)));
        }
        Window.builder()
                .setUpperGui(PagedGui.ofItems(structure(plugin, player, icons.size()), icons))
                .setTitle(ShopMenu.line(title))
                .setViewer(player)
                .build()
                .open();
    }

    static Structure structure(HyzenCore plugin, Player player, int itemCount) {
        int contentRows = Math.max(1, Math.min(5, (itemCount + 8) / 9));
        String[] pattern = new String[contentRows + 1];
        for (int i = 0; i < contentRows; i++) {
            pattern[i] = CONTENT_ROW;
        }
        pattern[contentRows] = NAV_ROW;
        return new Structure(pattern)
                .addIngredient('x', Markers.CONTENT_LIST_SLOT_HORIZONTAL)
                .addIngredient('#', Item.EMPTY)
                .addIngredient('<', ShopMenu.pageButton(-1))
                .addIngredient('>', ShopMenu.pageButton(1))
                .addIngredient('C', Item.builder()
                        .setItemProvider(ShopMenu.button(Material.BARRIER, "<red>Close"))
                        .addClickHandler(click -> Schedulers.entity(plugin, player, player::closeInventory, () -> { }))
                        .build());
    }
}
