package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import xyz.xenondevs.invui.gui.Markers;
import xyz.xenondevs.invui.gui.PagedGui;
import xyz.xenondevs.invui.gui.Structure;
import xyz.xenondevs.invui.item.BoundItem;
import xyz.xenondevs.invui.item.Item;
import xyz.xenondevs.invui.item.ItemProvider;
import xyz.xenondevs.invui.item.ItemWrapper;
import xyz.xenondevs.invui.window.Window;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/** Items and money waiting to be collected. Bounded by the mailbox cap, so one query fills it. */
final class MailboxMenu {

    private static final MiniMessage MINI = MiniMessage.miniMessage();
    private static final String CONTENT_ROW = "x x x x x x x x x";
    private static final String NAV_ROW = "< # # A C # # # >";

    private final HyzenCore plugin;
    private final AuctionModule module;
    private final Player player;

    private PagedGui<Item> gui;

    MailboxMenu(HyzenCore plugin, AuctionModule module, Player player) {
        this.plugin = plugin;
        this.module = module;
        this.player = player;
    }

    void open() {
        fetch(claims -> Window.builder()
                .setUpperGui(gui(claims))
                .setTitle(line(module.settings().mailboxTitle()))
                .setViewer(player)
                .build()
                .open());
    }

    private void fetch(Consumer<List<Claim>> then) {
        module.repository().claims(player.getUniqueId(), module.settings().mailboxCap())
                .thenAccept(claims -> Schedulers.entity(plugin, player, () -> then.accept(claims), () -> { }))
                .exceptionally(error -> {
                    plugin.messages().send(player, "ah-unavailable");
                    plugin.getLogger().warning("Auction mailbox failed: " + error.getMessage());
                    return null;
                });
    }

    PagedGui<Item> gui(List<Claim> claims) {
        gui = PagedGui.ofItems(structure(), icons(claims));
        return gui;
    }

    private Structure structure() {
        int rows = module.settings().menuRows();
        String[] pattern = new String[rows];
        Arrays.fill(pattern, 0, rows - 1, CONTENT_ROW);
        pattern[rows - 1] = NAV_ROW;

        return new Structure(pattern)
                .addIngredient('x', Markers.CONTENT_LIST_SLOT_HORIZONTAL)
                .addIngredient('#', Item.EMPTY)
                .addIngredient('<', pageButton(-1))
                .addIngredient('>', pageButton(1))
                .addIngredient('A', claimAllButton())
                .addIngredient('C', backButton());
    }

    private List<Item> icons(List<Claim> claims) {
        List<Item> out = new ArrayList<>(claims.size());
        for (Claim claim : claims) {
            out.add(icon(claim));
        }
        return out;
    }

    private Item icon(Claim claim) {
        // A damaged claim is still the player's property, so it is shown and reported, never hidden.
        if (claim.damaged()) {
            return Item.builder().setItemProvider(button(Material.BARRIER,
                    "<red>Damaged claim #" + claim.id() + "\n<gray>Contact staff to recover this.")).build();
        }
        Item.Builder<?> builder = Item.builder()
                .setItemProvider(viewer -> new ItemWrapper(render(claim)))
                .addClickHandler(click -> Schedulers.entity(plugin, player, () -> take(claim), () -> { }));
        if (!claim.ready()) {
            builder.updatePeriodically(20);
        }
        return builder.build();
    }

    private ItemStack render(Claim claim) {
        ItemStack stack = claim.isMoney()
                ? new ItemStack(Material.GOLD_INGOT)
                : claim.item().clone();
        ItemMeta meta = stack.getItemMeta();
        if (claim.isMoney()) {
            meta.displayName(line("<gold>" + module.economy().format(claim.money())));
        }
        List<Component> lore = meta.lore() == null ? new ArrayList<>() : new ArrayList<>(meta.lore());
        lore.add(line("<dark_gray>"));
        lore.add(line("<gray>Reason: <white>" + reason(claim)));
        lore.add(line("<gray>Waiting: <white>" + since(claim.createdAt())));
        lore.add(line("<dark_gray>"));
        lore.add(claim.ready()
                ? line("<green>Click to claim")
                : line("<yellow>Ready in " + remaining(claim.readyAt())));
        meta.lore(lore);
        stack.setItemMeta(meta);
        return stack;
    }

    private void take(Claim claim) {
        if (!claim.ready()) {
            plugin.messages().send(player, "ah-claim-not-ready",
                    Messages.placeholder("time", remaining(claim.readyAt())));
            return;
        }
        module.claim(player, claim.id());
        // The claim resolves asynchronously, so re-read rather than assuming it left the mailbox.
        Schedulers.entityLater(plugin, player, this::refresh, () -> { }, 10L);
    }

    private void refresh() {
        if (gui == null) {
            return;
        }
        fetch(claims -> gui.setContent(icons(claims)));
    }

    private Item claimAllButton() {
        return Item.builder()
                .setItemProvider(button(Material.HOPPER, "<green>Claim everything"))
                .addClickHandler(click -> Schedulers.entity(plugin, player, () -> {
                    module.claimAll(player);
                    Schedulers.entityLater(plugin, player, this::refresh, () -> { }, 20L);
                }, () -> { }))
                .build();
    }

    private Item backButton() {
        return Item.builder()
                .setItemProvider(button(Material.BARRIER, "<red>Back"))
                .addClickHandler(click -> Schedulers.entity(plugin, player,
                        () -> new AuctionMenu(plugin, module, player).open(), () -> { }))
                .build();
    }

    private Item pageButton(int step) {
        String name = step > 0 ? "<yellow>Next page" : "<yellow>Previous page";
        return BoundItem.pagedBuilder()
                .setItemProvider((viewer, paged) -> {
                    int target = paged.getPage() + step;
                    return target >= 0 && target < paged.getPageCount()
                            ? button(Material.ARROW, name) : ItemProvider.EMPTY;
                })
                .addClickHandler((item, paged, click) -> {
                    int target = paged.getPage() + step;
                    if (target >= 0 && target < paged.getPageCount()) {
                        paged.setPage(target);
                    }
                })
                .build();
    }

    private static String reason(Claim claim) {
        return switch (claim.reason()) {
            case SALE_PROCEEDS -> "your item sold";
            case PURCHASE -> "you bought it";
            case EXPIRED -> "listing expired";
            case CANCELLED -> "listing cancelled";
            case REFUND -> "refund";
            case REDELIVERY -> "inventory was full";
            case ADMIN -> "staff action";
            case ORDER -> "your buy order";
        };
    }

    private static String since(Instant when) {
        return brief(Duration.between(when, Instant.now())) + " ago";
    }

    private static String remaining(Instant when) {
        return brief(Duration.between(Instant.now(), when));
    }

    private static String brief(Duration duration) {
        long seconds = Math.max(0, duration.toSeconds());
        if (seconds < 60) {
            return seconds + "s";
        }
        if (seconds < 3600) {
            return (seconds / 60) + "m";
        }
        return seconds < 86400 ? (seconds / 3600) + "h" : (seconds / 86400) + "d";
    }

    private static ItemProvider button(Material material, String nameAndLore) {
        String[] parts = nameAndLore.split("\n");
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(line(parts[0]));
        if (parts.length > 1) {
            List<Component> lore = new ArrayList<>(parts.length - 1);
            for (int i = 1; i < parts.length; i++) {
                lore.add(line(parts[i]));
            }
            meta.lore(lore);
        }
        stack.setItemMeta(meta);
        return new ItemWrapper(stack);
    }

    private static Component line(String miniMessage) {
        return MINI.deserialize(miniMessage).decoration(TextDecoration.ITALIC, false);
    }
}
