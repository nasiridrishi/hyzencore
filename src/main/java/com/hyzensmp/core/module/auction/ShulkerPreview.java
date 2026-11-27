package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.block.ShulkerBox;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import xyz.xenondevs.invui.gui.Gui;
import xyz.xenondevs.invui.gui.Structure;
import xyz.xenondevs.invui.item.Item;
import xyz.xenondevs.invui.item.ItemWrapper;
import xyz.xenondevs.invui.window.Window;

/** AH16: look inside a listed shulker before buying it. Copies only, nothing can be taken out. */
final class ShulkerPreview {

    private ShulkerPreview() {
    }

    static boolean isShulker(ItemStack stack) {
        return stack != null && Tag.SHULKER_BOXES.isTagged(stack.getType())
                && stack.getItemMeta() instanceof BlockStateMeta meta && meta.getBlockState() instanceof ShulkerBox;
    }

    static void open(HyzenCore plugin, Player player, Listing listing, Runnable back) {
        ItemStack[] contents = ((ShulkerBox) ((BlockStateMeta) listing.item().getItemMeta()).getBlockState())
                .getInventory().getContents();
        Gui gui = Gui.of(new Structure(
                "# # # # # # # # #", "# # # # # # # # #", "# # # # # # # # #", "# # # # B # # # #")
                .addIngredient('#', Item.EMPTY)
                .addIngredient('B', Item.builder()
                        .setItemProvider(AuctionMenu.button(Material.ARROW, "<yellow>Back"))
                        .addClickHandler(click -> Schedulers.entity(plugin, player, back, () -> { }))
                        .build()));
        for (int i = 0; i < Math.min(27, contents.length); i++) {
            if (contents[i] != null && !contents[i].getType().isAir()) {
                gui.setItem(i, Item.simple(new ItemWrapper(contents[i].clone())));
            }
        }
        Window.builder()
                .setUpperGui(gui)
                .setTitle(AuctionMenu.line("<dark_gray>Inside: " + AuctionMenu.pretty(listing.itemType())
                        + " <gray>from " + listing.sellerName()))
                .setViewer(player)
                .build()
                .open();
    }
}
