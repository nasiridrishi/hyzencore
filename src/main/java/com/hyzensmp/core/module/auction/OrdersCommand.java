package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/** {@code /orders}: the menu by default, plus text forms of every action. */
final class OrdersCommand extends HyzenCommand {

    private static final String ADMIN = "hyzen.auction.admin";
    private static final int PAGE = 10;

    private final AuctionModule module;

    OrdersCommand(HyzenCore plugin, AuctionModule module) {
        super(plugin, "hyzen.auction.use", true);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        Player player = player(sender);
        BuyOrders orders = module.orders();
        if (!module.available() || orders == null) {
            plugin.messages().send(player, "ah-unavailable");
            return;
        }
        if (args.length == 0) {
            orders.openMenu(player);
            return;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "create", "new" -> create(player, orders, args);
            case "fill", "deliver" -> fill(player, orders, args);
            case "cancel" -> {
                Long id = args.length < 2 ? null : parseLong(args[1]);
                if (id == null) {
                    plugin.messages().send(player, "order-usage");
                    return;
                }
                orders.cancel(player, id);
            }
            case "mine" -> {
                if (args.length > 1 && args[1].equalsIgnoreCase("text")) {
                    mine(player, orders);
                } else {
                    orders.openMine(player);
                }
            }
            case "list" -> list(player, orders);
            case "admin" -> admin(player, orders, args);
            default -> plugin.messages().send(player, "order-usage");
        }
    }

    private void create(Player player, BuyOrders orders, String[] args) {
        if (args.length < 4) {
            plugin.messages().send(player, "order-usage");
            return;
        }
        ItemStack wanted;
        if (args[1].equalsIgnoreCase("hand")) {
            wanted = player.getInventory().getItemInMainHand();
            if (wanted.getType().isAir()) {
                plugin.messages().send(player, "order-hand-empty");
                return;
            }
        } else {
            Material material = Material.matchMaterial(args[1]);
            if (material == null || !material.isItem() || material.isAir()) {
                plugin.messages().send(player, "order-unknown-item", Messages.placeholder("item", args[1]));
                return;
            }
            if (OrderMatch.NEED_HAND.contains(material)) {
                plugin.messages().send(player, "order-needs-hand",
                        Messages.placeholder("item", AuctionMenu.pretty(material.getKey().toString())));
                return;
            }
            wanted = new ItemStack(material);
        }
        Integer amount = parseInt(args[2]);
        if (amount == null) {
            plugin.messages().send(player, "order-amount-bounds",
                    Messages.placeholder("max", String.valueOf(orders.maxAmount(wanted))));
            return;
        }
        BigDecimal price = AuctionModule.parsePrice(args[3]);
        if (price == null) {
            plugin.messages().send(player, "ah-price-unreadable");
            return;
        }
        orders.create(player, wanted, amount, price);
    }

    private void fill(Player player, BuyOrders orders, String[] args) {
        Long id = args.length < 2 ? null : parseLong(args[1]);
        Integer amount = args.length < 3 ? Integer.valueOf(0) : parseInt(args[2]);
        if (id == null || amount == null || amount < 0) {
            plugin.messages().send(player, "order-usage");
            return;
        }
        orders.repository().byId(id).thenAccept(order -> Schedulers.entity(plugin, player,
                        () -> orders.fill(player, order, amount), () -> { }))
                .exceptionally(error -> fail(player, "fill", error));
    }

    private void list(Player player, BuyOrders orders) {
        orders.repository().open(PAGE).thenAccept(open -> {
            if (open.isEmpty()) {
                plugin.messages().send(player, "order-list-empty");
                return;
            }
            plugin.messages().send(player, "order-list-header");
            for (BuyOrder order : open) {
                plugin.messages().sendRaw(player,
                        "<gray>#<white><id></white> <yellow><left>x <item></yellow><extra> <gold><price></gold> <gray>each, by <white><buyer></white> <dark_gray>(<done>/<total>)",
                        Messages.placeholder("id", String.valueOf(order.id())),
                        Messages.placeholder("left", String.valueOf(order.remaining())),
                        Messages.placeholder("item", AuctionMenu.pretty(order.itemType())),
                        Messages.placeholder("extra", order.matchKey().contains("|") ? " (enchanted or brewed)" : ""),
                        Messages.placeholder("price", module.economy().format(order.unitPrice())),
                        Messages.placeholder("buyer", order.buyerName()),
                        Messages.placeholder("done", String.valueOf(order.delivered())),
                        Messages.placeholder("total", String.valueOf(order.total())));
            }
        }).exceptionally(error -> fail(player, "list", error));
    }

    private void mine(Player player, BuyOrders orders) {
        orders.repository().byBuyer(player.getUniqueId(), PAGE).thenAccept(own -> {
            if (own.isEmpty()) {
                plugin.messages().send(player, "order-mine-empty");
                return;
            }
            plugin.messages().send(player, "order-mine-header",
                    Messages.placeholder("count", String.valueOf(own.stream().filter(BuyOrder::open).count())),
                    Messages.placeholder("cap", String.valueOf(orders.settings().maxActive())));
            for (BuyOrder order : own) {
                plugin.messages().sendRaw(player,
                        "<gray>#<white><id></white> <yellow><item></yellow> <white><done>/<total></white> <gold><price></gold> <gray>each <dark_gray>(<status>)",
                        Messages.placeholder("id", String.valueOf(order.id())),
                        Messages.placeholder("item", AuctionMenu.pretty(order.itemType())),
                        Messages.placeholder("done", String.valueOf(order.delivered())),
                        Messages.placeholder("total", String.valueOf(order.total())),
                        Messages.placeholder("price", module.economy().format(order.unitPrice())),
                        Messages.placeholder("status", order.status().name().toLowerCase(Locale.ROOT)));
            }
        }).exceptionally(error -> fail(player, "mine", error));
    }

    private void admin(Player player, BuyOrders orders, String[] args) {
        if (!player.hasPermission(ADMIN)) {
            plugin.messages().send(player, "no-permission");
            return;
        }
        Long id = args.length < 3 ? null : parseLong(args[2]);
        if (id == null) {
            plugin.messages().send(player, "order-usage");
            return;
        }
        if (args[1].equalsIgnoreCase("expire")) {
            orders.repository().expireNow(id).thenAccept(done -> plugin.messages().sendRaw(player,
                            done ? "<green>Order backdated; the next sweep expires and refunds it."
                                    : "<red>No open order with that id."))
                    .exceptionally(error -> fail(player, "admin expire", error));
            return;
        }
        if (args[1].equalsIgnoreCase("backdate")) {
            int days = orders.settings().keepDays() + 1;
            orders.repository().backdateEnd(id, days).thenAccept(done -> plugin.messages().sendRaw(player,
                            done ? "<green>Order end moved back " + days + " days; the next sweep deletes it."
                                    : "<red>No ended order with that id."))
                    .exceptionally(error -> fail(player, "admin backdate", error));
            return;
        }
        plugin.messages().send(player, "order-usage");
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            Stream<String> base = Stream.of("create", "fill", "cancel", "mine", "list");
            if (sender.hasPermission(ADMIN)) {
                base = Stream.concat(base, Stream.of("admin"));
            }
            return base.filter(s -> s.startsWith(args[0].toLowerCase(Locale.ROOT))).toList();
        }
        if (args.length == 2 && (args[0].equalsIgnoreCase("create") || args[0].equalsIgnoreCase("new"))) {
            String typed = args[1].toLowerCase(Locale.ROOT);
            return Stream.concat(Stream.of("hand"), Arrays.stream(Material.values())
                            .filter(material -> material.isItem() && !material.isAir() && !material.isLegacy())
                            .map(material -> material.getKey().getKey()))
                    .filter(name -> name.startsWith(typed)).limit(40).toList();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("mine")) {
            return List.of("text");
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("admin") && sender.hasPermission(ADMIN)) {
            return Stream.of("expire", "backdate").filter(s -> s.startsWith(args[1].toLowerCase(Locale.ROOT))).toList();
        }
        return List.of();
    }

    private Void fail(Player player, String what, Throwable error) {
        plugin.messages().send(player, "ah-unavailable");
        plugin.getLogger().warning("Buy order " + what + " failed: " + error.getMessage());
        return null;
    }

    private static Long parseLong(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }

    private static Integer parseInt(String raw) {
        try {
            return Integer.parseInt(raw.replace(",", "").replace("_", ""));
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }
}
