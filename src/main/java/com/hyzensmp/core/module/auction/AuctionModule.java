package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.module.chatfilter.ChatFilterModule;
import com.hyzensmp.core.module.economy.EconomyModule;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * The auction house.
 *
 * <p>A sale pays the seller inside the same transaction that ends the listing and charges the buyer
 * (#133). Only a configured claim delay holds the payout in {@code auction_claims} for the seller to
 * collect instead, which is kept as a staff reversal window.
 */
public final class AuctionModule implements Module, Listener {

    /** Long enough that no healthy round trip hits it, short enough that a lost release self-heals. */
    private static final long ACTION_TIMEOUT_MILLIS = 10_000L;

    private final ActionLock locks = new ActionLock(ACTION_TIMEOUT_MILLIS);

    private HyzenCore plugin;
    private EconomyService economy;
    private AuctionRepository repository;
    private AuctionSettings settings;
    private AuctionSweeper sweeper;
    private ListingAnnouncer announcer;
    private BuyOrders orders;

    @Override
    public String id() {
        return "auction";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        this.settings = AuctionSettings.from(plugin.getConfig().getConfigurationSection("modules.auction"));
        for (String unknown : settings.unknownBlockedItems()) {
            plugin.getLogger().warning("Auction blocked-items: '" + unknown + "' is not a material; it blocks nothing.");
        }

        // Registered even when unavailable. The command is declared in plugin.yml either way, and
        // Bukkit answers an executor-less command with a bare usage line that explains nothing.
        new AhCommand(plugin, this).register("ah");
        new OrdersCommand(plugin, this).register("orders");

        if (plugin.database() == null) {
            plugin.getLogger().warning("Auction house inactive: it needs storage.type: postgres.");
            return;
        }
        if (!(plugin.modules().get("economy") instanceof EconomyModule economyModule)) {
            plugin.getLogger().warning("Auction house inactive: the economy module is not active.");
            return;
        }
        this.economy = economyModule.economy();
        this.repository = new AuctionRepository(plugin, plugin.database());
        repository.nameIndexed().thenAccept(indexed -> {
            if (!indexed) {
                plugin.getLogger().warning("Auction name search has no trigram index (pg_trgm unavailable); it works, but scans every renamed listing.");
            }
        }).exceptionally(error -> null);

        this.announcer = new ListingAnnouncer(plugin, this,
                plugin.getConfig().getConfigurationSection("modules.auction.announce"));
        this.orders = new BuyOrders(plugin, this, new OrderRepository(plugin.database()),
                OrderSettings.from(plugin.getConfig().getConfigurationSection("modules.auction.orders")));
        this.sweeper = new AuctionSweeper(plugin, repository, settings, orders);
        sweeper.start();
        auditUncredited();
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    @Override
    public void onDisable(HyzenCore plugin) {
        if (sweeper != null) {
            sweeper.stop();
        }
    }

    /**
     * Whether the module actually came up. {@code ModuleManager} registers a module whenever its
     * enable returns normally, so callers must check this rather than a null-free instance.
     */
    public boolean available() {
        return repository != null;
    }

    public AuctionRepository repository() {
        return repository;
    }

    public AuctionSettings settings() {
        return settings;
    }

    public EconomyService economy() {
        return economy;
    }

    BuyOrders orders() {
        return orders;
    }

    // --- selling ---

    /** Validates before opening, so nobody types a price for something that was never listable. */
    void openSellPrompt(Player player) {
        openSellPrompt(player, HAND);
    }

    /** Main hand, which /ah sell and the hotbar habit use; the inventory picker passes a slot instead. */
    static final int HAND = -1;

    static ItemStack itemAt(Player player, int slot) {
        return slot == HAND ? player.getInventory().getItemInMainHand() : player.getInventory().getItem(slot);
    }

    void openSellPrompt(Player player, int slot) {
        if (!available()) {
            plugin.messages().send(player, "ah-unavailable");
            return;
        }
        ItemStack hand = itemAt(player, slot);
        ItemGuard.Refusal refusal = ItemGuard.check(hand, settings.blockedItems(), settings.blockedNames());
        if (refusal != null) {
            plugin.messages().send(player, refusal.messageKey(),
                    Messages.placeholder("item", refusal.detail()));
            return;
        }
        if (!ChatFilterModule.allowsItemName(plugin, player, hand)) {
            return;
        }
        new SellPrompt(plugin, this, player, hand, slot).open();
    }

    /** A typed price to money, or null. Accepts k/m/b, since anvil fields make long numbers painful. */
    static BigDecimal parsePrice(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim().replace(",", "").replace("_", "").replace(" ", "");
        if (text.isEmpty()) {
            return null;
        }
        int shift = switch (Character.toLowerCase(text.charAt(text.length() - 1))) {
            case 'k' -> 3;
            case 'm' -> 6;
            case 'b' -> 9;
            default -> 0;
        };
        if (shift > 0) {
            text = text.substring(0, text.length() - 1);
        }
        try {
            BigDecimal value = new BigDecimal(text).movePointRight(shift);
            // Guard before SQL: a huge exponent parses fine here and then fails opaquely on NUMERIC(18,2).
            if (value.signum() <= 0 || value.scale() > 2 || value.precision() > 12) {
                return null;
            }
            return value.setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException | ArithmeticException notANumber) {
            return null;
        }
    }

    /**
     * List whatever the player is holding; must run on the player's own thread. The item is taken
     * before the insert, because the reverse ordering duplicates on a crash and loss beats dupes.
     */
    void sell(Player player, BigDecimal price) {
        sell(player, price, HAND);
    }

    void sell(Player player, BigDecimal price, int slot) {
        if (!available()) {
            plugin.messages().send(player, "ah-unavailable");
            return;
        }
        if (price == null || price.compareTo(settings.minPrice()) < 0
                || price.compareTo(settings.maxPrice()) > 0) {
            plugin.messages().send(player, "ah-price-bounds",
                    Messages.placeholder("min", economy.format(settings.minPrice())),
                    Messages.placeholder("max", economy.format(settings.maxPrice())));
            return;
        }
        ItemStack hand = itemAt(player, slot);
        ItemGuard.Refusal refusal = ItemGuard.check(hand, settings.blockedItems(), settings.blockedNames());
        if (refusal != null) {
            plugin.messages().send(player, refusal.messageKey(),
                    Messages.placeholder("item", refusal.detail()));
            return;
        }
        if (!ChatFilterModule.allowsItemName(plugin, player, hand)) {
            return;
        }
        if (!locks.acquire(player.getUniqueId())) {
            plugin.messages().send(player, "ah-busy");
            return;
        }

        ItemStack listed = hand.clone();
        if (slot == HAND) {
            player.getInventory().setItemInMainHand(null);
        } else {
            player.getInventory().setItem(slot, null);
        }
        int cap = listingCap(player);
        plugin.getLogger().info("Auction list: player=" + player.getUniqueId() + " item="
                + listed.getType().getKey() + " x" + listed.getAmount() + " price=" + price.toPlainString());

        repository.insert(player.getUniqueId(), player.getName(), listed, price,
                        settings.payoutFor(price), Instant.now().plus(settings.listingDuration()),
                        cap, settings.mailboxCap())
                .whenComplete((id, error) -> {
                    locks.release(player.getUniqueId());
                    if (error != null) {
                        returnItem(player, listed);
                        plugin.messages().send(player, "ah-unavailable");
                        plugin.getLogger().warning("Auction listing failed for " + player.getName()
                                + ": " + error.getMessage());
                        return;
                    }
                    if (id == null) {
                        returnItem(player, listed);
                        explainCap(player, cap);
                        return;
                    }
                    plugin.messages().send(player, "ah-listed",
                            Messages.placeholder("id", String.valueOf(id)),
                            Messages.placeholder("price", economy.format(price)));
                    Schedulers.entity(plugin, player, () -> announcer.listed(player, id, listed, price), () -> { });
                });
    }

    /** Pull an active listing and mail the item back. The seller's only escape from a bad price. */
    void cancel(Player player, long id) {
        if (!available()) {
            plugin.messages().send(player, "ah-unavailable");
            return;
        }
        if (!locks.acquire(player.getUniqueId())) {
            plugin.messages().send(player, "ah-busy");
            return;
        }
        repository.cancel(id, player.getUniqueId()).whenComplete((cancelled, error) -> {
            locks.release(player.getUniqueId());
            if (error != null) {
                plugin.messages().send(player, "ah-unavailable");
                plugin.getLogger().warning("Auction cancel " + id + " failed: " + error.getMessage());
                return;
            }
            plugin.messages().send(player, cancelled ? "ah-cancelled" : "ah-cancel-missing",
                    Messages.placeholder("id", String.valueOf(id)));
        });
    }

    /** The insert refuses without saying which cap stopped it, and the two have opposite fixes. */
    private void explainCap(Player player, int listingCap) {
        repository.caps(player.getUniqueId()).thenAccept(caps -> {
            if (caps.activeListings() >= listingCap) {
                plugin.messages().send(player, "ah-cap-listings",
                        Messages.placeholder("count", String.valueOf(caps.activeListings())),
                        Messages.placeholder("cap", String.valueOf(listingCap)));
            } else {
                plugin.messages().send(player, "ah-cap-mailbox",
                        Messages.placeholder("count", String.valueOf(caps.unclaimed())),
                        Messages.placeholder("cap", String.valueOf(settings.mailboxCap())));
            }
        }).exceptionally(error -> {
            plugin.messages().send(player, "ah-cap-reached");
            return null;
        });
    }

    /** Highest {@code hyzen.auction.listings.<n>} the player holds, mirroring the homes convention. */
    int listingCap(Player player) {
        if (player.hasPermission("hyzen.auction.listings.unlimited")) {
            return Integer.MAX_VALUE;
        }
        int cap = settings.defaultListingCap();
        for (var permission : player.getEffectivePermissions()) {
            if (!permission.getValue() || !permission.getPermission().startsWith("hyzen.auction.listings.")) {
                continue;
            }
            try {
                cap = Math.max(cap, Integer.parseInt(
                        permission.getPermission().substring("hyzen.auction.listings.".length())));
            } catch (NumberFormatException notANumber) {
                // hyzen.auction.listings.unlimited and any other suffix that is not a count.
            }
        }
        return cap;
    }

    /** Hand an unlisted item back, or mail it if there is no room. Never drops it on the floor. */
    void returnItem(Player player, ItemStack stack) {
        boolean scheduled = Schedulers.entity(plugin, player, () -> {
            if (!player.getInventory().addItem(stack).isEmpty()) {
                repository.redeliver(player.getUniqueId(), stack);
            }
        }, () -> repository.redeliver(player.getUniqueId(), stack));
        // A player who already quit runs neither branch.
        if (!scheduled) {
            repository.redeliver(player.getUniqueId(), stack);
        }
    }

    // --- buying ---

    /** Open the confirm window for a listing. Must run on the player's own thread. */
    void openBuyPrompt(Player player, Listing listing) {
        if (refuseBuy(player, listing)) {
            return;
        }
        new BuyPrompt(plugin, this, player, listing).open();
    }

    /**
     * Buy a listing outright. Everything that can be checked cheaply is checked before the
     * transaction, so the common refusals never touch money; the transaction itself is the only
     * thing that can decide the race.
     */
    void buy(Player player, Listing listing) {
        if (refuseBuy(player, listing)) {
            return;
        }
        if (!locks.acquire(player.getUniqueId())) {
            plugin.messages().send(player, "ah-busy");
            return;
        }
        repository.buy(listing.id(), player.getUniqueId(), player.getName(), listing.price(), economy,
                        settings.claimDelay().toSeconds())
                .whenComplete((sale, error) -> {
                    locks.release(player.getUniqueId());
                    if (error != null) {
                        plugin.messages().send(player, "ah-unavailable");
                        plugin.getLogger().warning("Auction buy " + listing.id() + " failed: " + error.getMessage());
                        return;
                    }
                    switch (sale.outcome()) {
                        case GONE -> plugin.messages().send(player, "ah-buy-gone");
                        case INSUFFICIENT_FUNDS -> plugin.messages().send(player, "ah-buy-insufficient",
                                Messages.placeholder("price", economy.format(listing.price())),
                                Messages.placeholder("balance", economy.format(economy.balance(player.getUniqueId()))));
                        case SOLD -> completed(player, listing, sale);
                    }
                });
    }

    private void completed(Player player, Listing listing, AuctionRepository.Sale sale) {
        economy.refresh(player.getUniqueId(), sale.seller());
        flagIfSuspicious(player, sale);
        plugin.getLogger().info("Auction sale: listing=" + listing.id() + " buyer=" + player.getUniqueId()
                + " seller=" + sale.seller() + " price=" + listing.price().toPlainString());
        plugin.messages().send(player, "ah-bought",
                Messages.placeholder("count", String.valueOf(sale.amount())),
                Messages.placeholder("item", AuctionMenu.pretty(sale.itemType())),
                Messages.placeholder("price", economy.format(listing.price())));
        notifySeller(listing.id(), sale, player.getName());
        // The item is already safe in a claim; this just spares the buyer a trip to /ah claims.
        claimItem(player, sale.claimId());
    }

    /**
     * Flags a pair that trades with itself too often, which is what laundering through an alt looks
     * like. Deliberately does not block: at this player count friends will trip any threshold, and
     * there is no appeals process yet, so a wrong block would strand two players.
     */
    private void flagIfSuspicious(Player buyer, AuctionRepository.Sale sale) {
        repository.pairActivity(buyer.getUniqueId(), sale.seller(), settings.altGuardWindow())
                .thenAccept(pair -> {
                    if (pair.trades() < settings.altGuardTrades()
                            && pair.total().compareTo(settings.altGuardValue()) < 0) {
                        return;
                    }
                    plugin.getLogger().warning("Auction alt-guard: " + buyer.getName() + " has bought "
                            + pair.trades() + " listing(s) from " + sale.sellerName() + " worth "
                            + economy.format(pair.total()) + " in the last "
                            + settings.altGuardWindow().toHours() + "h. See /ah admin suspicious.");
                }).exceptionally(error -> {
                    plugin.getLogger().warning("Alt-guard check failed: " + error.getMessage());
                    return null;
                });
    }

    /** An offline seller hears about it on their next join instead; see {@link #onJoin}. */
    private void notifySeller(long listingId, AuctionRepository.Sale sale, String buyerName) {
        Player seller = plugin.getServer().getPlayer(sale.seller());
        if (seller == null) {
            return;
        }
        repository.markSellerNotified(listingId).exceptionally(error -> null);
        plugin.messages().send(seller, sale.paid() ? "ah-sold" : "ah-sold-held",
                Messages.placeholder("count", String.valueOf(sale.amount())),
                Messages.placeholder("item", AuctionMenu.pretty(sale.itemType())),
                Messages.placeholder("player", buyerName),
                Messages.placeholder("amount", economy.format(sale.payout())));
    }

    /** True when the purchase was refused here. Every case gets its own message. */
    private boolean refuseBuy(Player player, Listing listing) {
        if (!available()) {
            plugin.messages().send(player, "ah-unavailable");
            return true;
        }
        if (!economy.ready()) {
            plugin.messages().send(player, "economy-not-ready");
            return true;
        }
        if (listing == null || listing.status() != Listing.Status.ACTIVE
                || listing.expiresAt().isBefore(Instant.now())) {
            plugin.messages().send(player, "ah-buy-gone");
            return true;
        }
        if (listing.seller().equals(player.getUniqueId())) {
            plugin.messages().send(player, "ah-buy-own");
            return true;
        }
        if (!plugin.canTrade(player)) {
            plugin.messages().send(player, "ah-buy-in-combat");
            return true;
        }
        if (!hasRoomFor(player, listing.item())) {
            plugin.messages().send(player, "ah-buy-no-room");
            return true;
        }
        return false;
    }

    /**
     * Whether the stack fits without spilling. The mailbox would catch an overflow, but taking money
     * for something that lands there instead of in the player's hands is not what they clicked.
     */
    private static boolean hasRoomFor(Player player, ItemStack stack) {
        int needed = stack.getAmount();
        for (ItemStack slot : player.getInventory().getStorageContents()) {
            if (slot == null || slot.getType().isAir()) {
                needed -= stack.getMaxStackSize();
            } else if (slot.isSimilar(stack)) {
                needed -= Math.max(0, slot.getMaxStackSize() - slot.getAmount());
            }
            if (needed <= 0) {
                return true;
            }
        }
        return false;
    }

    /** Staff pull. Returns the item to the seller, or takes it out of circulation entirely. */
    void staffRemove(Player staff, long id, boolean confiscate) {
        if (!available()) {
            plugin.messages().send(staff, "ah-unavailable");
            return;
        }
        repository.removeListing(id, staff.getUniqueId(), staff.getName(), confiscate)
                .whenComplete((pulled, error) -> {
                    if (error != null) {
                        plugin.messages().send(staff, "ah-unavailable");
                        plugin.getLogger().warning("Auction staff removal of " + id + " failed: "
                                + error.getMessage());
                        return;
                    }
                    if (!Boolean.TRUE.equals(pulled)) {
                        plugin.messages().send(staff, "ah-admin-not-active",
                                Messages.placeholder("id", String.valueOf(id)));
                        return;
                    }
                    plugin.getLogger().info("Auction staff removal: listing=" + id + " staff="
                            + staff.getUniqueId() + " confiscated=" + confiscate);
                    plugin.messages().send(staff, confiscate ? "ah-admin-taken" : "ah-admin-removed",
                            Messages.placeholder("id", String.valueOf(id)));
                });
    }

    // --- claiming ---

    /**
     * Money settles in one transaction. An item cannot: handing a stack to an inventory is not
     * something a database rolls back, so it keeps the reserve, deliver, release shape.
     */
    void claim(Player player, long claimId) {
        if (!economy.ready()) {
            plugin.messages().send(player, "economy-not-ready");
            return;
        }
        // Matches only MONEY rows, so an item claim falls through untouched.
        repository.claimMoney(claimId, player.getUniqueId(), economy).thenAccept(paid -> {
            if (paid != null) {
                economy.refresh(player.getUniqueId());
                plugin.messages().send(player, "ah-claim-money",
                        Messages.placeholder("amount", economy.format(paid)));
                return;
            }
            claimItem(player, claimId);
        }).exceptionally(error -> {
            plugin.messages().send(player, "ah-claim-failed");
            plugin.getLogger().warning("Auction money claim " + claimId + " rolled back: " + error.getMessage());
            return null;
        });
    }

    void openMailbox(Player player) {
        new MailboxMenu(plugin, this, player).open();
    }

    void openMyListings(Player player) {
        new MyListingsMenu(plugin, this, player).open();
    }

    void openHistory(Player player) {
        openHistory(player, () -> openMyListings(player));
    }

    /** Back returns to whichever menu opened it. */
    void openHistory(Player player, Runnable back) {
        new HistoryMenu(plugin, this, player, back).open();
    }

    /**
     * On join: what sold while they were away, then any sale money still sitting in the mailbox from
     * before payouts went straight to the balance, then whatever the mailbox still holds.
     */
    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        Schedulers.entityLater(plugin, player, () -> repository.takeUntoldSales(id)
                .thenAccept(untold -> {
                    if (untold.sales() > 0 && player.isOnline()) {
                        plugin.messages().send(player, "ah-sold-away",
                                Messages.placeholder("count", String.valueOf(untold.sales())),
                                Messages.placeholder("amount", economy.format(untold.total())));
                    }
                })
                .thenCompose(ignored -> settings.claimDelay().isZero() ? payWaitingMoney(player) : done())
                .thenCompose(ignored -> repository.countUnclaimed(id))
                .thenAccept(waiting -> {
                    if (waiting > 0 && player.isOnline()) {
                        plugin.messages().send(player, "ah-mailbox-waiting",
                                Messages.placeholder("count", String.valueOf(waiting)));
                    }
                }).exceptionally(error -> {
                    plugin.getLogger().warning("Auction join summary failed for " + player.getName()
                            + ": " + error.getMessage());
                    return null;
                }), () -> { }, 40L);
    }

    private static CompletableFuture<Void> done() {
        return CompletableFuture.completedFuture(null);
    }

    /** Money claims written before #133 (or during a claim delay that has since been set to 0). */
    private CompletableFuture<Void> payWaitingMoney(Player player) {
        UUID id = player.getUniqueId();
        return repository.claims(id, settings.mailboxCap()).thenCompose(claims -> {
            CompletableFuture<BigDecimal> total = CompletableFuture.completedFuture(BigDecimal.ZERO);
            for (Claim claim : claims) {
                if (claim.isMoney() && claim.ready() && !claim.damaged()) {
                    total = total.thenCompose(sum -> repository.claimMoney(claim.id(), id, economy)
                            .thenApply(paid -> paid == null ? sum : sum.add(paid)));
                }
            }
            return total.thenAccept(sum -> {
                if (sum.signum() > 0) {
                    economy.refresh(id);
                    if (player.isOnline()) {
                        plugin.messages().send(player, "ah-proceeds-paid",
                                Messages.placeholder("amount", economy.format(sum)));
                    }
                }
            });
        });
    }

    /** One at a time: in parallel these raced the inventory and printed a message per claim. */
    void claimAll(Player player) {
        if (!economy.ready()) {
            plugin.messages().send(player, "economy-not-ready");
            return;
        }
        repository.claims(player.getUniqueId(), settings.mailboxCap()).thenAccept(claims -> {
            List<Claim> ready = claims.stream().filter(claim -> claim.ready() && !claim.damaged()).toList();
            if (ready.isEmpty()) {
                plugin.messages().send(player, "ah-claims-empty");
                return;
            }
            Schedulers.entity(plugin, player, () -> takeNext(player, ready, 0, new int[2], BigDecimal.ZERO),
                    () -> { });
        }).exceptionally(error -> {
            plugin.messages().send(player, "ah-unavailable");
            plugin.getLogger().warning("Auction claim-all failed: " + error.getMessage());
            return null;
        });
    }

    /** counts[0] is items delivered, counts[1] is 1 once the inventory is full: items stop, money does not. */
    private void takeNext(Player player, List<Claim> claims, int index, int[] counts, BigDecimal money) {
        if (index >= claims.size() || !player.isOnline()) {
            if (counts[1] == 1) {
                plugin.messages().send(player, "ah-claim-partial");
            }
            plugin.messages().send(player, "ah-claim-all",
                    Messages.placeholder("items", String.valueOf(counts[0])),
                    Messages.placeholder("money", economy.format(money)));
            return;
        }
        Claim claim = claims.get(index);
        if (claim.isMoney()) {
            repository.claimMoney(claim.id(), player.getUniqueId(), economy).whenComplete((paid, error) -> {
                BigDecimal total = paid == null ? money : money.add(paid);
                if (paid != null) {
                    economy.refresh(player.getUniqueId());
                }
                Schedulers.entity(plugin, player,
                        () -> takeNext(player, claims, index + 1, counts, total), () -> { });
            });
            return;
        }
        if (counts[1] == 1 || player.getInventory().firstEmpty() == -1) {
            counts[1] = 1;
            takeNext(player, claims, index + 1, counts, money);
            return;
        }
        repository.reserveClaim(claim.id(), player.getUniqueId()).whenComplete((reserved, error) -> {
            Schedulers.entity(plugin, player, () -> {
                if (reserved != null && !reserved.damaged()) {
                    if (player.getInventory().firstEmpty() == -1) {
                        repository.releaseClaim(reserved.id());
                        counts[1] = 1;
                        takeNext(player, claims, index + 1, counts, money);
                        return;
                    }
                    deliverQuietly(player, reserved);
                    counts[0]++;
                }
                takeNext(player, claims, index + 1, counts, money);
            }, () -> { });
        });
    }

    private void claimItem(Player player, long claimId) {
        repository.reserveClaim(claimId, player.getUniqueId()).thenAccept(claim -> {
            if (claim == null) {
                plugin.messages().send(player, "ah-claim-missing");
                return;
            }
            if (claim.damaged()) {
                repository.releaseClaim(claim.id());
                plugin.messages().send(player, "ah-claim-damaged", Messages.placeholder("id", String.valueOf(claim.id())));
                plugin.getLogger().warning("Auction claim " + claim.id() + " holds an item that cannot be decoded.");
                return;
            }
            Schedulers.entity(plugin, player,
                    () -> deliver(player, claim),
                    () -> repository.releaseClaim(claim.id()));
        }).exceptionally(error -> {
            plugin.messages().send(player, "ah-unavailable");
            plugin.getLogger().warning("Auction claim " + claimId + " failed: " + error.getMessage());
            return null;
        });
    }

    private void deliverQuietly(Player player, Claim claim) {
        Map<Integer, ItemStack> leftover = player.getInventory().addItem(claim.item());
        markDelivered(player, claim);
        for (ItemStack extra : leftover.values()) {
            repository.redeliver(player.getUniqueId(), extra).exceptionally(error -> {
                plugin.getLogger().severe("LOST ITEM: could not re-mail " + extra.getAmount() + "x "
                        + extra.getType() + " to " + player.getName() + " after claim "
                        + claim.id() + ": " + error.getMessage());
                return null;
            });
        }
    }

    private void deliver(Player player, Claim claim) {
        ItemStack stack = claim.item();
        Map<Integer, ItemStack> leftover = player.getInventory().addItem(stack);
        markDelivered(player, claim);
        if (!leftover.isEmpty()) {
            // Never drop it on the floor: mail it back instead, so a full inventory cannot lose it.
            for (ItemStack extra : leftover.values()) {
                repository.redeliver(player.getUniqueId(), extra).exceptionally(error -> {
                    // The original claim is already consumed, so a failure here loses the item.
                    plugin.getLogger().severe("LOST ITEM: could not re-mail " + extra.getAmount() + "x "
                            + extra.getType() + " to " + player.getName() + " after claim "
                            + claim.id() + ": " + error.getMessage());
                    return null;
                });
            }
            plugin.messages().send(player, "ah-claim-partial");
            return;
        }
        plugin.messages().send(player, "ah-claim-item",
                Messages.placeholder("count", String.valueOf(stack.getAmount())),
                Messages.placeholder("item", AuctionMenu.pretty(claim.itemType())));
    }

    private void markDelivered(Player player, Claim claim) {
        repository.markDelivered(claim.id()).exceptionally(error -> {
            plugin.getLogger().severe("Claim " + claim.id() + " was handed to " + player.getName()
                    + " but not marked delivered, so the stale sweep will offer it again: " + error.getMessage());
            return null;
        });
    }

    private void auditUncredited() {
        repository.uncreditedMoney(Duration.ofMinutes(5)).thenAccept(rows -> {
            for (String row : rows) {
                plugin.getLogger().severe("UNCREDITED CLAIM " + row + " (claimed but never paid; repay by hand)");
            }
        }).exceptionally(error -> {
            plugin.getLogger().warning("Could not audit uncredited claims: " + error.getMessage());
            return null;
        });
    }
}
