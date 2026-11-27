package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Arrays;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

/**
 * Dispatcher for {@code /ah}. Every branch that moves an item or money delegates to
 * {@link AuctionModule}, which holds the per-player lock; nothing here mutates anything itself.
 */
final class AhCommand extends HyzenCommand {

    private static final String ADMIN = "hyzen.auction.admin";
    private static final int PAGE = 20;

    private final AuctionModule module;

    AhCommand(HyzenCore plugin, AuctionModule module) {
        super(plugin, "hyzen.auction.use", true);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        Player player = player(sender);
        if (!module.available()) {
            plugin.messages().send(player, "ah-unavailable");
            return;
        }
        if (args.length == 0) {
            browse(player);
            return;
        }
        switch (args[0].toLowerCase()) {
            case "browse" -> browse(player);
            case "search" -> search(player, args);
            case "seller" -> {
                if (args.length != 2) {
                    plugin.messages().send(player, "ah-seller-usage");
                    return;
                }
                SearchPrompt.seller(plugin, player, new AuctionMenu(plugin, module, player), args[1]);
            }
            case "sell" -> sell(player, args);
            case "buy" -> buy(player, args);
            case "cancel" -> cancel(player, args);
            case "mailbox", "expired" -> module.openMailbox(player);
            case "selling" -> module.openMyListings(player);
            case "sold" -> module.openHistory(player);
            case "claims" -> claims(player, args);
            case "claim" -> claim(player, args);
            case "mine" -> {
                if (args.length > 1 && args[1].equalsIgnoreCase("text")) {
                    mine(player);
                } else {
                    module.openMyListings(player);
                }
            }
            case "history" -> module.openHistory(player);
            case "orders" -> module.orders().openMenu(player);
            case "admin" -> admin(player, args);
            // DonutSMP habit: /ah diamond searches, so anything that is not a subcommand is a query.
            default -> SearchPrompt.resolve(plugin, module, player, new AuctionMenu(plugin, module, player),
                    String.join(" ", args));
        }
    }

    private void browse(Player player) {
        new AuctionMenu(plugin, module, player).open();
    }

    private void search(Player player, String[] args) {
        if (args.length < 2) {
            plugin.messages().send(player, "ah-search-usage");
            return;
        }
        String query = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        SearchPrompt.resolve(plugin, module, player, new AuctionMenu(plugin, module, player), query);
    }

    /** With a price, list straight away. Without one, open the anvil and let the player type it. */
    private void sell(Player player, String[] args) {
        if (args.length < 2) {
            module.openSellPrompt(player);
            return;
        }
        BigDecimal price = AuctionModule.parsePrice(args[1]);
        if (price == null) {
            plugin.messages().send(player, "ah-price-unreadable");
            return;
        }
        module.sell(player, price);
    }

    /** With {@code confirm} it goes straight through; otherwise it opens the same window the grid does. */
    private void buy(Player player, String[] args) {
        Long id = args.length < 2 ? null : parseLong(args[1]);
        if (id == null) {
            plugin.messages().send(player, "ah-usage");
            return;
        }
        boolean skipPrompt = args.length >= 3 && args[2].equalsIgnoreCase("confirm");
        module.repository().byId(id).thenAccept(listing -> {
            if (listing == null) {
                plugin.messages().send(player, "ah-buy-gone");
                return;
            }
            Schedulers.entity(plugin, player, () -> {
                if (skipPrompt) {
                    module.buy(player, listing);
                } else {
                    module.openBuyPrompt(player, listing);
                }
            }, () -> { });
        }).exceptionally(error -> fail(player, "buy", error));
    }

    private void cancel(Player player, String[] args) {
        Long id = args.length < 2 ? null : parseLong(args[1]);
        if (id == null) {
            plugin.messages().send(player, "ah-usage");
            return;
        }
        module.cancel(player, id);
    }

    /** The GUI is the mailbox now; the old chat listing stays reachable as /ah claims text. */
    private void claims(Player player, String[] args) {
        if (args.length > 1 && args[1].equalsIgnoreCase("text")) {
            listClaims(player);
            return;
        }
        module.openMailbox(player);
    }

    private void listClaims(Player player) {
        module.repository().claims(player.getUniqueId(), PAGE).thenAccept(claims -> {
            if (claims.isEmpty()) {
                plugin.messages().send(player, "ah-claims-empty");
                return;
            }
            plugin.messages().send(player, "ah-claims-header",
                    Messages.placeholder("count", String.valueOf(claims.size())));
            for (Claim claim : claims) {
                String what = claim.isMoney()
                        ? module.economy().format(claim.money())
                        : claim.damaged() ? "damaged item, contact staff"
                        : claim.amount() + "x " + AuctionMenu.pretty(claim.itemType());
                plugin.messages().sendRaw(player, "<gray>#<white><id></white> <yellow><what></yellow> <dark_gray>(<reason>)</dark_gray>",
                        Messages.placeholder("id", String.valueOf(claim.id())),
                        Messages.placeholder("what", what),
                        Messages.placeholder("reason", claim.reason().name().toLowerCase()));
            }
        }).exceptionally(error -> fail(player, "claims", error));
    }

    private void claim(Player player, String[] args) {
        if (args.length < 2) {
            plugin.messages().send(player, "ah-usage");
            return;
        }
        if (args[1].equalsIgnoreCase("all")) {
            module.claimAll(player);
            return;
        }
        Long id = parseLong(args[1]);
        if (id == null) {
            plugin.messages().send(player, "ah-usage");
            return;
        }
        module.claim(player, id);
    }

    private void mine(Player player) {
        var repository = module.repository();
        repository.bySeller(player.getUniqueId(), PAGE).thenCombine(repository.countActive(player.getUniqueId()), (listings, total) -> {
            if (listings.isEmpty()) {
                plugin.messages().send(player, "ah-mine-empty");
                return null;
            }
            int cap = module.listingCap(player);
            plugin.messages().send(player, "ah-mine-header",
                    Messages.placeholder("count", String.valueOf(total)),
                    Messages.placeholder("cap", cap == Integer.MAX_VALUE ? "unlimited" : String.valueOf(cap)));
            for (Listing listing : listings) {
                plugin.messages().sendRaw(player,
                        "<gray>#<white><id></white> <yellow><count>x <item></yellow> <gold><price></gold> <dark_gray>(<left> left)</dark_gray>",
                        Messages.placeholder("id", String.valueOf(listing.id())),
                        Messages.placeholder("count", String.valueOf(listing.amount())),
                        Messages.placeholder("item", AuctionMenu.pretty(listing.itemType())),
                        Messages.placeholder("price", module.economy().format(listing.price())),
                        Messages.placeholder("left", remaining(listing.expiresAt())));
            }
            return null;
        }).exceptionally(error -> fail(player, "mine", error));
    }

    private void admin(Player player, String[] args) {
        if (!player.hasPermission(ADMIN)) {
            plugin.messages().send(player, "no-permission");
            return;
        }
        if (args.length >= 2 && args[1].equalsIgnoreCase("corrupt")) {
            module.repository().corruptCount().thenAccept(count -> plugin.messages().sendRaw(player,
                    "<gray>Active listings with undecodable items: <white><count></white>",
                    Messages.placeholder("count", String.valueOf(count))))
                    .exceptionally(error -> fail(player, "admin corrupt", error));
            return;
        }
        if (args.length >= 3 && (args[1].equalsIgnoreCase("remove") || args[1].equalsIgnoreCase("take"))) {
            Long id = parseLong(args[2]);
            if (id == null) {
                plugin.messages().send(player, "ah-usage");
                return;
            }
            module.staffRemove(player, id, args[1].equalsIgnoreCase("take"));
            return;
        }
        if (args.length >= 3 && args[1].equalsIgnoreCase("inspect")) {
            Long id = parseLong(args[2]);
            if (id == null) {
                plugin.messages().send(player, "ah-usage");
                return;
            }
            inspect(player, id);
            return;
        }
        if (args.length >= 3 && (args[1].equalsIgnoreCase("listings") || args[1].equalsIgnoreCase("history"))) {
            java.util.UUID who = resolve(args[2]);
            if (who == null) {
                plugin.messages().send(player, "player-not-found", Messages.placeholder("player", args[2]));
                return;
            }
            if (args[1].equalsIgnoreCase("listings")) {
                staffListings(player, who, args[2]);
            } else {
                staffHistory(player, who, args[2]);
            }
            return;
        }
        if (args.length >= 2 && args[1].equalsIgnoreCase("suspicious")) {
            suspicious(player);
            return;
        }
        if (args.length >= 3 && args[1].equalsIgnoreCase("expire")) {
            Long id = parseLong(args[2]);
            if (id == null) {
                plugin.messages().send(player, "ah-usage");
                return;
            }
            module.repository().expireNow(id).thenAccept(done -> plugin.messages().sendRaw(player,
                    done ? "<green>Listing backdated; the next sweep will mail it."
                            : "<red>No active listing with that id."))
                    .exceptionally(error -> fail(player, "admin expire", error));
            return;
        }
        plugin.messages().send(player, "ah-usage");
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            Stream<String> base = Stream.of("browse", "search", "seller", "sell", "buy", "cancel", "mailbox", "claims",
                    "claim", "mine", "history", "expired", "selling", "sold", "orders");
            if (sender.hasPermission(ADMIN)) {
                base = Stream.concat(base, Stream.of("admin"));
            }
            return base.filter(s -> s.startsWith(args[0].toLowerCase())).toList();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("admin") && sender.hasPermission(ADMIN)) {
            return Stream.of("corrupt", "expire", "suspicious", "remove", "take", "inspect",
                            "listings", "history")
                    .filter(s -> s.startsWith(args[1].toLowerCase())).toList();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("claim")) {
            return List.of("all");
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("seller")) {
            return org.bukkit.Bukkit.getOnlinePlayers().stream().filter(online -> visibleTo(sender, online))
                    .map(Player::getName).filter(name -> name.toLowerCase().startsWith(args[1].toLowerCase())).toList();
        }
        return List.of();
    }

    /** The full record, its claims, and the log rows reachable through the actor index. */
    private void inspect(Player staff, long id) {
        module.repository().inspect(id).thenAccept(view -> {
            if (view == null) {
                plugin.messages().sendRaw(staff, "<red>No listing #<id>.",
                        Messages.placeholder("id", String.valueOf(id)));
                return;
            }
            plugin.messages().sendRaw(staff, "<gold>Listing #<id> <dark_gray>(<status>)</dark_gray>",
                    Messages.placeholder("id", String.valueOf(view.id())),
                    Messages.placeholder("status", view.status()));
            line(staff, "item", view.amount() + "x " + view.itemType()
                    + (view.displayName() == null ? "" : " named '" + view.displayName() + "'"));
            line(staff, "seller", view.sellerName() + " " + view.seller());
            line(staff, "price", module.economy().format(view.price())
                    + " (payout " + module.economy().format(view.payout()) + ")");
            line(staff, "listed", String.valueOf(view.createdAt()));
            line(staff, "expires", String.valueOf(view.expiresAt()));
            if (view.buyer() != null) {
                line(staff, "bought by", view.buyerName() + " " + view.buyer() + " at " + view.soldAt());
            }
            if (view.cancelledBy() != null) {
                line(staff, "pulled by", name(view.cancelledBy()) + " at " + view.cancelledAt());
            }
            module.repository().claimsForListing(id).thenAccept(claims -> {
                for (Claim claim : claims) {
                    line(staff, "claim #" + claim.id(), claim.reason().name().toLowerCase()
                            + " to " + name(claim.owner())
                            + (claim.isMoney() ? " " + module.economy().format(claim.money()) : ""));
                }
            }).exceptionally(error -> fail(staff, "inspect claims", error));
            logFor(staff, view);
        }).exceptionally(error -> fail(staff, "inspect", error));
    }

    /**
     * hyzen_auction_log has no listing_id index and is built to reach millions, so the rows are
     * reached through the two players' histories on (actor, created_at DESC) instead of scanning.
     */
    private void logFor(Player staff, AuctionRepository.AdminView view) {
        module.repository().history(view.seller(), 200).thenAccept(rows -> {
            List<AuctionRepository.Entry> mine = rows.stream()
                    .filter(e -> e.listingId() != null && e.listingId() == view.id()).toList();
            for (AuctionRepository.Entry entry : mine) {
                line(staff, entry.kind().toLowerCase(), entry.createdAt()
                        + (entry.counterparty() == null ? "" : " with " + name(entry.counterparty())));
            }
        }).exceptionally(error -> fail(staff, "inspect log", error));
    }

    private void staffListings(Player staff, java.util.UUID who, String label) {
        var repository = module.repository();
        repository.bySeller(who, PAGE).thenCombine(repository.countActive(who), (listings, total) -> {
            if (listings.isEmpty()) {
                plugin.messages().sendRaw(staff, "<gray><player> has no active listings.",
                        Messages.placeholder("player", label));
                return null;
            }
            plugin.messages().sendRaw(staff, "<gold><player>'s listings <gray>(<count>)</gray>",
                    Messages.placeholder("player", label),
                    Messages.placeholder("count", String.valueOf(total)));
            for (Listing listing : listings) {
                line(staff, "#" + listing.id(), listing.amount() + "x " + listing.itemType()
                        + " for " + module.economy().format(listing.price()));
            }
            return null;
        }).exceptionally(error -> fail(staff, "admin listings", error));
    }

    private void staffHistory(Player staff, java.util.UUID who, String label) {
        module.repository().history(who, PAGE).thenAccept(entries -> {
            if (entries.isEmpty()) {
                plugin.messages().sendRaw(staff, "<gray>Nothing recorded for <player>.",
                        Messages.placeholder("player", label));
                return;
            }
            plugin.messages().sendRaw(staff, "<gold><player>'s auction history",
                    Messages.placeholder("player", label));
            for (AuctionRepository.Entry entry : entries) {
                line(staff, entry.kind().toLowerCase(), entry.amount() + "x " + entry.itemKey()
                        + " " + module.economy().format(entry.price())
                        + (entry.counterparty() == null ? "" : " with " + name(entry.counterparty())));
            }
        }).exceptionally(error -> fail(staff, "admin history", error));
    }

    private void line(Player staff, String key, String value) {
        plugin.messages().sendRaw(staff, "  <gray><k>:</gray> <white><v></white>",
                Messages.placeholder("k", key), Messages.placeholder("v", value));
    }

    /** Online first, then the offline cache. Never a blocking Mojang lookup. */
    private static java.util.UUID resolve(String name) {
        Player online = org.bukkit.Bukkit.getPlayerExact(name);
        if (online != null) {
            return online.getUniqueId();
        }
        org.bukkit.OfflinePlayer cached = org.bukkit.Bukkit.getOfflinePlayerIfCached(name);
        return cached == null ? null : cached.getUniqueId();
    }

    /** The busiest trading pairs recently. Flagged, never blocked, so someone has to look. */
    private void suspicious(Player player) {
        AuctionSettings settings = module.settings();
        module.repository().busiestPairs(settings.altGuardWindow(), 10).thenAccept(pairs -> {
            if (pairs.isEmpty()) {
                plugin.messages().sendRaw(player, "<gray>No trades in the last <white><hours></white>h.",
                        Messages.placeholder("hours", String.valueOf(settings.altGuardWindow().toHours())));
                return;
            }
            plugin.messages().sendRaw(player, "<gold>Busiest pairs, last <white><hours></white>h "
                            + "<dark_gray>(flag at <trades> trades or <value>)</dark_gray>",
                    Messages.placeholder("hours", String.valueOf(settings.altGuardWindow().toHours())),
                    Messages.placeholder("trades", String.valueOf(settings.altGuardTrades())),
                    Messages.placeholder("value", module.economy().format(settings.altGuardValue())));
            for (AuctionRepository.Pair pair : pairs) {
                boolean over = pair.trades() >= settings.altGuardTrades()
                        || pair.total().compareTo(settings.altGuardValue()) >= 0;
                plugin.messages().sendRaw(player,
                        "<c><count>x</c> <white><buyer></white> <gray>bought from</gray> <white><seller></white> <gold><total></gold>"
                                .replace("<c>", over ? "<red>" : "<gray>").replace("</c>", over ? "</red>" : "</gray>"),
                        Messages.placeholder("count", String.valueOf(pair.trades())),
                        Messages.placeholder("buyer", name(pair.buyer())),
                        Messages.placeholder("seller", name(pair.seller())),
                        Messages.placeholder("total", module.economy().format(pair.total())));
            }
        }).exceptionally(error -> fail(player, "admin suspicious", error));
    }

    private static String name(java.util.UUID uuid) {
        String known = org.bukkit.Bukkit.getOfflinePlayer(uuid).getName();
        return known != null ? known : uuid.toString().substring(0, 8);
    }

    // --- helpers ---

    private Void fail(Player player, String what, Throwable error) {
        plugin.messages().send(player, "ah-unavailable");
        plugin.getLogger().warning("Auction " + what + " failed: " + error.getMessage());
        return null;
    }

    private static String remaining(Instant expiresAt) {
        Duration left = Duration.between(Instant.now(), expiresAt);
        if (left.isNegative()) {
            return "expired";
        }
        long hours = left.toHours();
        return hours > 0 ? hours + "h" : Math.max(1, left.toMinutes()) + "m";
    }

    private static Long parseLong(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }
}
