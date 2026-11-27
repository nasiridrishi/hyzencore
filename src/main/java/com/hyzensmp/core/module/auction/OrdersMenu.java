package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Schedulers;
import net.kyori.adventure.text.Component;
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

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** {@code /orders}: every open order to deliver to, or with {@code mine} the viewer's own to cancel. */
final class OrdersMenu {

    private static final String CONTENT_ROW = "x x x x x x x x x";
    private static final String OPEN_NAV = "< # A # M # I # >";
    private static final String MINE_NAV = "< # # B # I # # >";
    private static final int LIMIT = 270;

    private final HyzenCore plugin;
    private final AuctionModule module;
    private final BuyOrders orders;
    private final Player player;
    private final boolean mine;

    private PagedGui<Item> gui;
    private Item info;
    private Map<String, Integer> holdings = Map.of();
    private int openCount;

    OrdersMenu(HyzenCore plugin, AuctionModule module, BuyOrders orders, Player player, boolean mine) {
        this.plugin = plugin;
        this.module = module;
        this.orders = orders;
        this.player = player;
        this.mine = mine;
    }

    void open() {
        fetch(list -> Window.builder()
                .setUpperGui(gui(list))
                .setTitle(AuctionMenu.line(mine ? "<dark_gray>Your buy orders" : orders.settings().menuTitle()))
                .setViewer(player)
                .build()
                .open());
    }

    private void fetch(Consumer<List<BuyOrder>> then) {
        OrderRepository repository = orders.repository();
        (mine ? repository.byBuyer(player.getUniqueId(), LIMIT) : repository.open(LIMIT))
                .thenAccept(list -> Schedulers.entity(plugin, player, () -> {
                    holdings = mine ? Map.of() : orders.holdings(player);
                    openCount = (int) list.stream().filter(BuyOrder::open).count();
                    then.accept(list);
                }, () -> { }))
                .exceptionally(error -> {
                    plugin.messages().send(player, "ah-unavailable");
                    plugin.getLogger().warning("Buy order menu failed: " + error.getMessage());
                    return null;
                });
    }

    private PagedGui<Item> gui(List<BuyOrder> list) {
        gui = PagedGui.ofItems(structure(), icons(list));
        return gui;
    }

    private void refresh() {
        if (gui != null) {
            fetch(list -> {
                gui.setContent(icons(list));
                info.notifyWindows();
            });
        }
    }

    private void refreshSoon() {
        Schedulers.entityLater(plugin, player, this::refresh, () -> { }, 10L);
    }

    private Structure structure() {
        int rows = module.settings().menuRows();
        String[] pattern = new String[rows];
        Arrays.fill(pattern, 0, rows - 1, CONTENT_ROW);
        pattern[rows - 1] = mine ? MINE_NAV : OPEN_NAV;

        Structure structure = new Structure(pattern)
                .addIngredient('x', Markers.CONTENT_LIST_SLOT_HORIZONTAL)
                .addIngredient('#', Item.EMPTY)
                .addIngredient('<', pageButton(-1))
                .addIngredient('>', pageButton(1))
                .addIngredient('I', infoButton());
        if (mine) {
            return structure.addIngredient('B', link(Material.BARRIER, "<red>Back\n<gray>All buy orders",
                    () -> orders.openMenu(player)));
        }
        return structure
                .addIngredient('A', link(Material.GOLD_INGOT, "<yellow>Auction house",
                        () -> new AuctionMenu(plugin, module, player).open()))
                .addIngredient('M', link(Material.WRITABLE_BOOK, "<yellow>My orders\n<gray>See, and cancel, your own.",
                        () -> orders.openMine(player)));
    }

    private List<Item> icons(List<BuyOrder> list) {
        List<Item> out = new ArrayList<>(list.size());
        for (BuyOrder order : list) {
            out.add(mine ? mineIcon(order) : openIcon(order));
        }
        return out;
    }

    private Item openIcon(BuyOrder order) {
        boolean own = order.buyer().equals(player.getUniqueId());
        List<String> lore = new ArrayList<>(details(order));
        lore.add("<gray>Buyer: <white>" + order.buyerName());
        lore.add("<gray>Time left: <yellow>" + AuctionMenu.remaining(order.expiresAt()));
        lore.add("<dark_gray>");
        if (own) {
            lore.add("<yellow>Your order");
            lore.add("<dark_gray>Cancel it from My orders.");
        } else {
            int give = Math.min(holdings.getOrDefault(order.matchKey(), 0), order.remaining());
            if (give > 0) {
                BigDecimal pay = module.settings().payoutFor(order.unitPrice().multiply(BigDecimal.valueOf(give)));
                lore.add("<green>Click to deliver <white>" + give + "</white> and get <gold>" + money(pay));
            } else {
                lore.add("<red>You have none that fit.");
                lore.add("<dark_gray>Worn tools and filled containers don't count.");
            }
        }
        return Item.builder()
                .setItemProvider(new ItemWrapper(render(order, lore)))
                .addClickHandler(click -> Schedulers.entity(plugin, player, () -> {
                    if (own) {
                        plugin.messages().send(player, "order-own");
                        return;
                    }
                    orders.fill(player, order, 0);
                    refreshSoon();
                }, () -> { }))
                .build();
    }

    private Item mineIcon(BuyOrder order) {
        List<String> lore = new ArrayList<>(details(order));
        lore.add("<dark_gray>");
        if (order.open()) {
            lore.add("<gray>Time left: <yellow>" + AuctionMenu.remaining(order.expiresAt()));
            lore.add("<gray>Held for it: <gold>" + money(order.unitPrice().multiply(BigDecimal.valueOf(order.remaining()))));
            lore.add("<dark_gray>");
            lore.add("<red>Click to cancel");
            lore.add("<dark_gray>The unfilled part is refunded.");
        } else {
            lore.add(switch (order.status()) {
                case FILLED -> "<green>Filled";
                case CANCELLED -> "<gray>Cancelled, <gold>" + money(order.refunded()) + "</gold> refunded";
                case EXPIRED -> "<gray>Expired, <gold>" + money(order.refunded()) + "</gold> refunded";
                case ACTIVE -> "<yellow>Expiring now";
            });
            if (order.endedAt() != null && orders.settings().keepDays() > 0) {
                Instant gone = order.endedAt().plus(Duration.ofDays(orders.settings().keepDays()));
                lore.add("<dark_gray>Leaves this list in " + AuctionMenu.remaining(gone));
            }
        }
        Item.Builder<?> builder = Item.builder().setItemProvider(new ItemWrapper(render(order, lore)));
        if (order.open()) {
            builder.addClickHandler(click -> Schedulers.entity(plugin, player, () -> {
                orders.cancel(player, order.id());
                refreshSoon();
            }, () -> { }));
        }
        return builder.build();
    }

    private List<String> details(BuyOrder order) {
        return List.of(
                "<dark_gray>Order #" + order.id(),
                "<gray>Pays: <gold>" + money(order.unitPrice()) + "</gold> each",
                "<gray>Delivered: <white>" + order.delivered() + "</white> of <white>" + order.total());
    }

    private ItemStack render(BuyOrder order, List<String> lines) {
        ItemStack stack = order.template().clone();
        stack.setAmount(Math.max(1, Math.min(stack.getMaxStackSize(), order.remaining())));
        ItemMeta meta = stack.getItemMeta();
        List<Component> lore = meta.lore() == null ? new ArrayList<>() : new ArrayList<>(meta.lore());
        for (String line : lines) {
            lore.add(AuctionMenu.line(line));
        }
        meta.lore(lore);
        stack.setItemMeta(meta);
        return stack;
    }

    private Item infoButton() {
        OrderSettings settings = orders.settings();
        info = Item.builder()
                .setItemProvider(viewer -> AuctionMenu.button(Material.PAPER, mine
                        ? "<gold>Your buy orders\n<white>" + openCount + "<gray> of <white>" + settings.maxActive()
                                + "<gray> open"
                        : "<gold>Place a buy order"
                                + "\n<white>/orders create \\<item> \\<amount> \\<price each>"
                                + "\n<gray>Or hold one: <white>/orders create hand 16 2.5k"
                                + "\n<dark_gray>Your money is held until it fills, expires or you cancel."
                                + "\n<dark_gray>" + settings.maxActive() + " open at most, "
                                + settings.duration().toDays() + " days each."))
                .build();
        return info;
    }

    private Item link(Material material, String label, Runnable target) {
        return Item.builder()
                .setItemProvider(AuctionMenu.button(material, label))
                .addClickHandler(click -> Schedulers.entity(plugin, player, target, () -> { }))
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

    private String money(BigDecimal amount) {
        return module.economy().format(amount);
    }
}
