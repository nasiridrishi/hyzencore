package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Schedulers;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import xyz.xenondevs.invui.gui.Gui;
import xyz.xenondevs.invui.gui.Structure;
import xyz.xenondevs.invui.item.Item;
import xyz.xenondevs.invui.item.ItemWrapper;
import xyz.xenondevs.invui.window.Window;

import java.util.ArrayList;
import java.util.List;

/** Pick what to sell from the whole inventory (AH25). Shows copies only; the prompt re-reads the slot at confirm. */
final class SellPickMenu {

    private final HyzenCore plugin;
    private final AuctionModule module;
    private final Player player;

    SellPickMenu(HyzenCore plugin, AuctionModule module, Player player) {
        this.plugin = plugin;
        this.module = module;
        this.player = player;
    }

    void open() {
        Gui gui = Gui.of(new Structure(
                "# # # # # # # # #", "# # # # # # # # #", "# # # # # # # # #", "# # # # # # # # #",
                "# # # # B # # # #")
                .addIngredient('#', Item.EMPTY)
                .addIngredient('B', Item.builder()
                        .setItemProvider(AuctionMenu.button(Material.BARRIER, "<red>Back"))
                        .addClickHandler(click -> Schedulers.entity(plugin, player,
                                () -> new AuctionMenu(plugin, module, player).open(), () -> { }))
                        .build()));
        // Laid out like the player's own inventory: storage rows on top, the hotbar along the bottom.
        for (int slot = 9; slot < 36; slot++) {
            gui.setItem(slot - 9, choice(slot));
        }
        for (int slot = 0; slot < 9; slot++) {
            gui.setItem(27 + slot, choice(slot));
        }
        Window.builder()
                .setUpperGui(gui)
                .setTitle(AuctionMenu.line("<dark_gray>Pick an item to sell"))
                .setViewer(player)
                .build()
                .open();
    }

    private Item choice(int slot) {
        ItemStack stack = player.getInventory().getItem(slot);
        if (stack == null || stack.getType().isAir()) {
            return Item.EMPTY;
        }
        ItemStack shown = stack.clone();
        ItemMeta meta = shown.getItemMeta();
        List<Component> lore = meta.lore() == null ? new ArrayList<>() : new ArrayList<>(meta.lore());
        lore.add(AuctionMenu.line("<dark_gray>"));
        lore.add(AuctionMenu.line("<green>Click to sell this"));
        meta.lore(lore);
        shown.setItemMeta(meta);
        return Item.builder()
                .setItemProvider(new ItemWrapper(shown))
                .addClickHandler(click -> Schedulers.entity(plugin, player,
                        () -> module.openSellPrompt(player, slot), () -> { }))
                .build();
    }
}
