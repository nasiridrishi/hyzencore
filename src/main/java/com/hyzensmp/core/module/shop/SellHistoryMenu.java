package com.hyzensmp.core.module.shop;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.entity.Player;
import xyz.xenondevs.invui.gui.PagedGui;
import xyz.xenondevs.invui.item.Item;
import xyz.xenondevs.invui.window.Window;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/** {@code /sellhistory}: one icon per sale, newest first, paged. */
final class SellHistoryMenu {

    private static final int LIMIT = 135;
    private static final int LINES = 8;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private final HyzenCore plugin;
    private final SellLedger ledger;
    private final EconomyService economy;
    private final Player player;
    private final String title;

    SellHistoryMenu(HyzenCore plugin, SellLedger ledger, EconomyService economy, Player player, String title) {
        this.plugin = plugin;
        this.ledger = ledger;
        this.economy = economy;
        this.player = player;
        this.title = title;
    }

    void open() {
        ledger.history(player.getUniqueId(), LIMIT)
                .thenAccept(sales -> Schedulers.entity(plugin, player, () -> show(sales), () -> { }))
                .exceptionally(error -> {
                    plugin.messages().send(player, "sellhistory-unavailable");
                    plugin.getLogger().warning("Sell history failed: " + error.getMessage());
                    return null;
                });
    }

    private void show(List<SellLedger.Sale> sales) {
        if (sales.isEmpty()) {
            plugin.messages().send(player, "sellhistory-empty");
            return;
        }
        List<Item> icons = new ArrayList<>(sales.size());
        for (SellLedger.Sale sale : sales) {
            icons.add(Item.simple(ShopMenu.button(sale.lines().getFirst().material(), describe(sale))));
        }
        Window.builder()
                .setUpperGui(PagedGui.ofItems(WorthMenu.structure(plugin, player, icons.size()), icons))
                .setTitle(ShopMenu.line(title))
                .setViewer(player)
                .build()
                .open();
    }

    private String describe(SellLedger.Sale sale) {
        StringBuilder out = new StringBuilder("<green>Sold " + ShopModule.items(sale.count()) + " for <gold>" + economy.format(sale.total()));
        List<SellLedger.Line> lines = sale.lines();
        for (int i = 0; i < lines.size(); i++) {
            if (i == LINES) {
                out.append("\n<gray>and ").append(lines.size() - LINES).append(" more");
                break;
            }
            SellLedger.Line line = lines.get(i);
            out.append("\n<white>").append(line.quantity()).append("x ").append(ShopModule.title(line.material()))
                    .append("<gray>: <gold>").append(economy.format(line.total()));
        }
        out.append("\n<gray>Via: <white>").append(via(sale.source()))
                .append("\n<dark_gray>").append(DATE.format(sale.soldAt())).append(", ").append(ago(sale.soldAt()));
        return out.toString();
    }

    private static String via(SellLedger.Source source) {
        return switch (source) {
            case GUI -> "sell window";
            case HAND -> "/sell hand";
            case SELLALL -> "/sellall";
            case SHOP -> "/shop";
        };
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
