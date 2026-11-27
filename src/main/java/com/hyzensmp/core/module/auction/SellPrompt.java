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
import xyz.xenondevs.invui.window.AnvilWindow;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * The GUI half of {@code /ah sell}: an anvil whose rename field is the price box.
 *
 * <p>The window shows a <em>copy</em> of the held item and takes nothing. The real stack is read
 * again at confirm time and compared against that copy, because the player keeps full use of their
 * inventory while this is open and can swap or spend what they were about to sell.
 */
final class SellPrompt {

    private static final MiniMessage MINI = MiniMessage.miniMessage();

    private final HyzenCore plugin;
    private final AuctionModule module;
    private final Player player;
    private final ItemStack preview;
    private final int slot;

    private String typed = "";
    private Item confirm;

    SellPrompt(HyzenCore plugin, AuctionModule module, Player player, ItemStack held) {
        this(plugin, module, player, held, AuctionModule.HAND);
    }

    SellPrompt(HyzenCore plugin, AuctionModule module, Player player, ItemStack held, int slot) {
        this.plugin = plugin;
        this.module = module;
        this.player = player;
        this.preview = held.clone();
        this.slot = slot;
    }

    void open() {
        AnvilWindow.builder()
                .setUpperGui(gui())
                .setTitle(MINI.deserialize(module.settings().sellTitle()))
                .setViewer(player)
                // The field would otherwise go dead the moment the preview slot looks empty.
                .setTextFieldAlwaysEnabled(true)
                .setResultAlwaysValid(true)
                .addRenameHandler(text -> {
                    typed = text == null ? "" : text;
                    confirm.notifyWindows();
                })
                .build()
                .open();
    }

    /** Slot 0 stays empty: the client prefills the rename field from the first input's name. */
    Gui gui() {
        confirm = confirmButton();
        return Gui.of(new Structure("# P C")
                .addIngredient('#', Item.EMPTY)
                .addIngredient('P', new ItemWrapper(previewStack()))
                .addIngredient('C', confirm));
    }

    // --- confirm ---

    private Item confirmButton() {
        return Item.builder()
                .setItemProvider(viewer -> confirmIcon())
                .addClickHandler(click -> {
                    BigDecimal price = AuctionModule.parsePrice(typed);
                    if (price == null) {
                        plugin.messages().send(player, "ah-price-unreadable");
                        return;
                    }
                    // Closing and selling both belong on the player's thread, and InvUI refuses a
                    // close made from inside the click it is still handling.
                    Schedulers.entity(plugin, player, () -> {
                        player.closeInventory();
                        if (!stillHolding()) {
                            plugin.messages().send(player, "ah-sell-changed");
                            return;
                        }
                        module.sell(player, price, slot);
                    }, () -> { });
                })
                .build();
    }

    private ItemProvider confirmIcon() {
        if (typed.isBlank()) {
            return icon(Material.GRAY_DYE, "<gray>Type a price",
                    "<dark_gray>Use the field above. 10k and 2.5m work.");
        }
        BigDecimal price = AuctionModule.parsePrice(typed);
        if (price == null) {
            return icon(Material.BARRIER, "<red>Not a price", "<gray>You typed: <white>" + typed);
        }
        AuctionSettings settings = module.settings();
        if (price.compareTo(settings.minPrice()) < 0 || price.compareTo(settings.maxPrice()) > 0) {
            return icon(Material.BARRIER, "<red>Out of range",
                    "<gray>Between <gold>" + module.economy().format(settings.minPrice())
                            + "</gold> and <gold>" + module.economy().format(settings.maxPrice()));
        }
        BigDecimal payout = settings.payoutFor(price);
        List<String> lore = new ArrayList<>();
        lore.add("<gray>Click to list this item.");
        if (payout.compareTo(price) != 0) {
            lore.add("<gray>You receive <gold>" + module.economy().format(payout));
        }
        lore.add("<dark_gray>Sells within " + settings.listingDuration().toHours() + "h or comes back.");
        return icon(Material.LIME_DYE, "<green>List for <gold>" + module.economy().format(price),
                lore.toArray(new String[0]));
    }

    /**
     * Whether the hand still holds what the window was opened on. Item equality is not enough on its
     * own: a stack of 32 and a stack of 64 of the same thing are similar but not the same listing.
     */
    private boolean stillHolding() {
        ItemStack hand = AuctionModule.itemAt(player, slot);
        return hand != null && hand.isSimilar(preview) && hand.getAmount() == preview.getAmount();
    }

    // --- rendering ---

    private ItemStack previewStack() {
        ItemStack stack = preview.clone();
        ItemMeta meta = stack.getItemMeta();
        List<Component> lore = meta.lore() == null ? new ArrayList<>() : new ArrayList<>(meta.lore());
        lore.add(line("<dark_gray>"));
        lore.add(line("<gray>This is what you are listing."));
        lore.add(line("<gray>Amount: <white>" + preview.getAmount()));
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
