package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import xyz.xenondevs.invui.gui.Markers;
import xyz.xenondevs.invui.gui.PagedGui;
import xyz.xenondevs.invui.gui.Structure;
import xyz.xenondevs.invui.item.BoundItem;
import xyz.xenondevs.invui.item.Item;
import xyz.xenondevs.invui.item.ItemProvider;
import xyz.xenondevs.invui.window.Window;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** What happened to the viewer's trades: sold, bought, expired, cancelled. Read-only. */
final class HistoryMenu {

    private static final String CONTENT_ROW = "x x x x x x x x x";
    private static final String NAV_ROW = "< # # # C # # # >";
    private static final int LIMIT = 135;

    private record Row(Instant when, String title, String itemKey, int amount, BigDecimal price, String detail) { }

    private final HyzenCore plugin;
    private final AuctionModule module;
    private final Player player;
    private final Runnable back;

    HistoryMenu(HyzenCore plugin, AuctionModule module, Player player, Runnable back) {
        this.plugin = plugin;
        this.module = module;
        this.player = player;
        this.back = back;
    }

    void open() {
        UUID me = player.getUniqueId();
        module.repository().history(me, LIMIT)
                .thenCombine(module.repository().sales(me, LIMIT), this::rows)
                .thenAccept(rows -> Schedulers.entity(plugin, player, () -> Window.builder()
                        .setUpperGui(PagedGui.ofItems(structure(), icons(rows)))
                        .setTitle(AuctionMenu.line("<dark_gray>Your auction history"))
                        .setViewer(player)
                        .build()
                        .open(), () -> { }))
                .exceptionally(error -> {
                    plugin.messages().send(player, "ah-unavailable");
                    plugin.getLogger().warning("Auction history failed: " + error.getMessage());
                    return null;
                });
    }

    /** LISTED is left out: the listing itself is in My Listings, or its outcome is here. */
    private List<Row> rows(List<AuctionRepository.Entry> log, List<AuctionRepository.Sold> sales) {
        List<Row> out = new ArrayList<>();
        for (AuctionRepository.Entry entry : log) {
            switch (entry.kind()) {
                case "SOLD" -> out.add(new Row(entry.createdAt(), "<aqua>Bought", entry.itemKey(), entry.amount(),
                        entry.price(), "<gray>From: <white>" + name(entry.counterparty())));
                case "EXPIRED" -> out.add(new Row(entry.createdAt(), "<yellow>Expired", entry.itemKey(),
                        entry.amount(), entry.price(), "<gray>Nobody bought it. Sent to your mailbox."));
                case "CANCELLED" -> out.add(new Row(entry.createdAt(), "<gray>Cancelled", entry.itemKey(),
                        entry.amount(), entry.price(), "<gray>Pulled. Sent to your mailbox."));
                default -> { }
            }
        }
        for (AuctionRepository.Sold sale : sales) {
            String paid = sale.payout().compareTo(sale.price()) == 0 ? ""
                    : "\n<gray>You got: <gold>" + module.economy().format(sale.payout());
            out.add(new Row(sale.soldAt(), "<green>Sold", sale.itemType(), sale.amount(), sale.price(),
                    "<gray>To: <white>" + sale.buyerName() + paid));
        }
        out.sort(Comparator.comparing(Row::when).reversed());
        return out.size() > LIMIT ? out.subList(0, LIMIT) : out;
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
                .addIngredient('C', backButton());
    }

    private List<Item> icons(List<Row> rows) {
        List<Item> out = new ArrayList<>(rows.size());
        for (Row row : rows) {
            Material material = Material.matchMaterial(row.itemKey());
            out.add(Item.simple(AuctionMenu.button(material == null || !material.isItem() ? Material.PAPER : material,
                    row.title() + " <white>" + row.amount() + "x " + AuctionMenu.pretty(row.itemKey())
                            + "\n<gray>Price: <gold>" + module.economy().format(row.price())
                            + "\n" + row.detail()
                            + "\n<dark_gray>" + ago(row.when()))));
        }
        return out;
    }

    private Item backButton() {
        return Item.builder()
                .setItemProvider(AuctionMenu.button(Material.BARRIER, "<red>Back"))
                .addClickHandler(click -> Schedulers.entity(plugin, player, back, () -> { }))
                .build();
    }

    private Item pageButton(int step) {
        String name = step > 0 ? "<yellow>Next page" : "<yellow>Previous page";
        return BoundItem.pagedBuilder()
                .setItemProvider((viewer, paged) -> {
                    int target = paged.getPage() + step;
                    return target >= 0 && target < paged.getPageCount()
                            ? AuctionMenu.button(Material.ARROW, name) : ItemProvider.EMPTY;
                })
                .addClickHandler((item, paged, click) -> {
                    int target = paged.getPage() + step;
                    if (target >= 0 && target < paged.getPageCount()) {
                        paged.setPage(target);
                    }
                })
                .build();
    }

    private static String name(UUID uuid) {
        if (uuid == null) {
            return "someone";
        }
        String known = Bukkit.getOfflinePlayer(uuid).getName();
        return known != null ? known : "someone";
    }

    private static String ago(Instant when) {
        long seconds = Math.max(0, Duration.between(when, Instant.now()).toSeconds());
        if (seconds < 60) {
            return seconds + "s ago";
        }
        if (seconds < 3600) {
            return (seconds / 60) + "m ago";
        }
        return seconds < 86400 ? (seconds / 3600) + "h ago" : (seconds / 86400) + "d ago";
    }
}
