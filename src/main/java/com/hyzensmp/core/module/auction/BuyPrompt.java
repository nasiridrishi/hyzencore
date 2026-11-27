package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Schedulers;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import xyz.xenondevs.invui.gui.Gui;
import xyz.xenondevs.invui.gui.Structure;
import xyz.xenondevs.invui.item.Item;
import xyz.xenondevs.invui.item.ItemProvider;
import xyz.xenondevs.invui.item.ItemWrapper;
import xyz.xenondevs.invui.window.Window;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** The buy confirmation. One instance per viewer, as InvUI requires. */
final class BuyPrompt {

    private static final MiniMessage MINI = MiniMessage.miniMessage();
    private static final String[] LAYOUT = { "# # # # # # # # #", "# # C # I # X # #", "# # # # # # # # #" };

    private final HyzenCore plugin;
    private final AuctionModule module;
    private final Player player;
    private final Listing listing;

    BuyPrompt(HyzenCore plugin, AuctionModule module, Player player, Listing listing) {
        this.plugin = plugin;
        this.module = module;
        this.player = player;
        this.listing = listing;
    }

    void open() {
        Window.builder()
                .setUpperGui(gui())
                .setTitle(MINI.deserialize(module.settings().buyTitle()))
                .setViewer(player)
                .build()
                .open();
    }

    Gui gui() {
        return Gui.of(new Structure(LAYOUT)
                .addIngredient('#', Item.EMPTY)
                .addIngredient('I', previewItem())
                .addIngredient('C', confirmButton())
                .addIngredient('X', cancelButton()));
    }

    private Item confirmButton() {
        return Item.builder()
                .setItemProvider(viewer -> icon(Material.LIME_DYE,
                        "<green>Buy for <gold>" + module.economy().format(listing.price()),
                        "<gray>Balance after: <gold>" + module.economy().format(
                                module.economy().balance(viewer.getUniqueId()).subtract(listing.price()))))
                .addClickHandler(click -> Schedulers.entity(plugin, player, () -> {
                    player.closeInventory();
                    module.buy(player, listing);
                }, () -> { }))
                .build();
    }

    private Item cancelButton() {
        return Item.builder()
                .setItemProvider(icon(Material.BARRIER, "<red>Cancel"))
                .addClickHandler(click -> Schedulers.entity(plugin, player, () -> {
                    player.closeInventory();
                    new AuctionMenu(plugin, module, player).open();
                }, () -> { }))
                .build();
    }

    /** A shulker's preview slot opens its contents; Back returns to this confirm window. */
    private Item previewItem() {
        if (!ShulkerPreview.isShulker(listing.item())) {
            return Item.simple(new ItemWrapper(preview()));
        }
        return Item.builder()
                .setItemProvider(new ItemWrapper(preview()))
                .addClickHandler(click -> Schedulers.entity(plugin, player,
                        () -> ShulkerPreview.open(plugin, player, listing, this::open), () -> { }))
                .build();
    }

    private ItemStack preview() {
        ItemStack stack = listing.item().clone();
        ItemMeta meta = stack.getItemMeta();
        List<Component> lore = meta.lore() == null ? new ArrayList<>() : new ArrayList<>(meta.lore());
        lore.add(line("<dark_gray>"));
        lore.add(line("<gray>Price: <gold>" + module.economy().format(listing.price())));
        lore.add(line("<gray>Seller: <white>" + listing.sellerName()));
        lore.add(line("<gray>Amount: <white>" + listing.amount()));
        if (ShulkerPreview.isShulker(listing.item())) {
            lore.add(line("<dark_gray>"));
            lore.add(line("<aqua>Click to see inside"));
        }
        meta.lore(lore);
        stack.setItemMeta(meta);
        return stack;
    }

    private static ItemProvider icon(Material material, String name, String... lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(line(name));
        List<Component> lines = new ArrayList<>(lore.length);
        for (String text : lore) {
            lines.add(line(text));
        }
        meta.lore(lines);
        stack.setItemMeta(meta);
        return new ItemWrapper(stack);
    }

    private static Component line(String miniMessage) {
        return MINI.deserialize(miniMessage).decoration(TextDecoration.ITALIC, false);
    }
}
