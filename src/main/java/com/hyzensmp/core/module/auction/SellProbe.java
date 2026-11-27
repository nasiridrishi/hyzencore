package com.hyzensmp.core.module.auction;

import org.bukkit.Material;
import org.bukkit.block.Container;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.inventory.meta.ItemMeta;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.storage.Database;
import net.kyori.adventure.text.Component;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * TEMPORARY. Drives the AH5 sell checks from the console, since they need a live server for
 * {@code ItemMeta} but no client. Delete with {@code com.hyzensmp.core.dev} once the AH is proven.
 */
public final class SellProbe {

    private static final Set<Material> BLOCKED = EnumSet.of(Material.BEDROCK);
    private static final Set<String> BLOCKED_NAMES = Set.of("slur");

    private SellProbe() {
    }

    /** A seller nobody can be, so the rows this leaves behind are unambiguous to clean up. */
    private static final UUID PROBE_SELLER = UUID.fromString("00000000-0000-4000-8000-0000000a4b05");
    private static final UUID PROBE_BUYER = UUID.fromString("00000000-0000-4000-8000-0000000a4b06");
    private static final UUID PROBE_STAFF = UUID.fromString("00000000-0000-4000-8000-0000000a4b07");

    public static void run(AuctionModule module, Database database, Consumer<String> log) {
        log.accept("== AH5 sell checks ==");
        int offline = prices(log) + items(log) + locks(log);

        if (module == null || !module.available()) {
            log.accept(offline == 0 ? "OFFLINE CHECKS PASS (no database; skipped caps and cancel)"
                    : offline + " FAILURE(S)");
            return;
        }
        // Off the main thread: the repository hands back futures this has to block on.
        ItemStack sample = new ItemStack(Material.DIAMOND, 8);
        Thread worker = new Thread(() -> {
            int failures = offline;
            try {
                failures += fixtures(module, database, log);
                failures += database(module, sample, log);
                failures += buying(module, sample, log);
                failures += auditing(module, sample, log);
                failures += staffTools(module, sample, log);
            } catch (Throwable failed) {
                log.accept("   FAIL   database checks threw: " + failed);
                failures++;
            }
            log.accept(failures == 0 ? "ALL PASS" : failures + " FAILURE(S)");
        }, "hyzen-sellprobe");
        worker.setDaemon(true);
        worker.start();
    }

    public static List<UUID> touched() {
        return List.of(PROBE_SELLER, PROBE_BUYER, PROBE_STAFF);
    }

    /** Removes an earlier run's rows, or -1 if it failed. Scoped to uuids no real player can hold. */
    public static int reset(Database database, Consumer<String> log) {
        if (database == null) {
            return 0;
        }
        try {
            int[] removed = database.transaction(connection -> new int[] {
                    // Claims first: auction_claims.listing_id references auction_listings.
                    delete(connection, "DELETE FROM auction_claims WHERE owner IN (?, ?, ?) "
                            + "OR listing_id IN (SELECT id FROM auction_listings "
                            + "WHERE seller IN (?, ?, ?) OR buyer IN (?, ?, ?))", 3),
                    delete(connection, "DELETE FROM hyzen_auction_log WHERE actor IN (?, ?, ?) "
                            + "OR counterparty IN (?, ?, ?)", 2),
                    delete(connection, "DELETE FROM auction_listings "
                            + "WHERE seller IN (?, ?, ?) OR buyer IN (?, ?, ?)", 2),
            }).join();
            log.accept(String.format("   reset  %d claim(s), %d log row(s), %d listing(s) from earlier runs",
                    removed[0], removed[1], removed[2]));
            return removed[0] + removed[1] + removed[2];
        } catch (Exception failed) {
            log.accept("   FAIL   the fixture reset threw: " + failed);
            return -1;
        }
    }

    private static int delete(Connection connection, String sql, int repeats) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            int index = 1;
            for (int repeat = 0; repeat < repeats; repeat++) {
                for (UUID probe : touched()) {
                    statement.setObject(index++, probe);
                }
            }
            return statement.executeUpdate();
        }
    }

    private static int fixtures(AuctionModule module, Database database, Consumer<String> log) {
        log.accept("-- fixtures from earlier runs --");
        if (reset(database, log) < 0) {
            return 1;
        }
        AuctionRepository repository = module.repository();
        AuctionRepository.Caps caps = repository.caps(PROBE_SELLER).join();
        int bad = assertTrue(log, "reset left no listings and no claims (got " + caps.activeListings()
                + "/" + caps.unclaimed() + ")", caps.activeListings() == 0 && caps.unclaimed() == 0);
        bad += assertTrue(log, "reset left no log rows",
                repository.history(PROBE_SELLER, 1).join().isEmpty()
                        && repository.history(PROBE_BUYER, 1).join().isEmpty()
                        && repository.history(PROBE_STAFF, 1).join().isEmpty());
        return bad;
    }

    /**
     * The caps query and the cancel round trip, through the real repository rather than a copy of
     * its SQL. Rows are left behind on purpose; clean them by seller uuid.
     */
    private static int database(AuctionModule module, ItemStack sample, Consumer<String> log) {
        log.accept("-- repository: caps and cancel --");
        AuctionRepository repository = module.repository();
        AuctionSettings settings = module.settings();
        BigDecimal price = new BigDecimal("100.00");
        Instant expires = Instant.now().plus(settings.listingDuration());
        int bad = 0;

        List<Long> listed = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Long id = repository.insert(PROBE_SELLER, "probe", sample, price,
                    settings.payoutFor(price), expires, 3, 100).join();
            bad += assertTrue(log, "insert " + (i + 1) + " of 3 under cap", id != null);
            if (id != null) {
                listed.add(id);
            }
        }

        Long overCap = repository.insert(PROBE_SELLER, "probe", sample, price,
                settings.payoutFor(price), expires, 3, 100).join();
        bad += assertTrue(log, "4th insert refused at cap 3", overCap == null);

        AuctionRepository.Caps caps = repository.caps(PROBE_SELLER).join();
        bad += assertTrue(log, "caps sees 3 listings, 0 unclaimed (got " + caps.activeListings()
                + "/" + caps.unclaimed() + ")", caps.activeListings() == 3 && caps.unclaimed() == 0);

        if (!listed.isEmpty()) {
            long first = listed.getFirst();
            bad += assertTrue(log, "cancel returns true", repository.cancel(first, PROBE_SELLER).join());
            // The claim flow tries money first, so an item claim has to fall through untouched.
            Claim mailed = repository.claims(PROBE_SELLER, 5).join().getFirst();
            bad += assertTrue(log, "claimMoney ignores an item claim",
                    repository.claimMoney(mailed.id(), PROBE_SELLER, module.economy()).join() == null);
            bad += assertTrue(log, "the item claim is still claimable",
                    repository.reserveClaim(mailed.id(), PROBE_SELLER).join() != null);
            repository.releaseClaim(mailed.id()).join();
            bad += assertTrue(log, "second cancel returns false",
                    !repository.cancel(first, PROBE_SELLER).join());
            bad += assertTrue(log, "cancel by a different seller returns false",
                    !repository.cancel(listed.get(1), UUID.randomUUID()).join());

            AuctionRepository.Caps after = repository.caps(PROBE_SELLER).join();
            bad += assertTrue(log, "cancel moved one listing to the mailbox (got "
                            + after.activeListings() + "/" + after.unclaimed() + ")",
                    after.activeListings() == 2 && after.unclaimed() == 1);
        }

        // The mailbox cap, which the insert refuses on separately from the listing cap.
        Long overMailbox = repository.insert(PROBE_SELLER, "probe", sample, price,
                settings.payoutFor(price), expires, 100, 1).join();
        bad += assertTrue(log, "insert refused at mailbox cap 1", overMailbox == null);

        log.accept("   note   rows left under " + PROBE_SELLER + ", " + PROBE_BUYER + " and " + PROBE_STAFF
                + "; the next run and /dbtest cleanup clear them.");
        return bad;
    }

    /** AH12: staff removal, and above all that a listing cannot be resolved twice. */
    private static int staffTools(AuctionModule module, ItemStack sample, Consumer<String> log) {
        log.accept("-- AH12: staff tools --");
        AuctionRepository repository = module.repository();
        AuctionSettings settings = module.settings();
        BigDecimal price = new BigDecimal("100.00");
        Instant expires = Instant.now().plus(settings.listingDuration());
        int bad = 0;

        long returned = repository.insert(PROBE_SELLER, "probe-seller", sample, price,
                settings.payoutFor(price), expires, 99, 999).join();
        bad += assertTrue(log, "remove pulls an active listing",
                repository.removeListing(returned, PROBE_STAFF, "probe-staff", false).join());
        AuctionRepository.AdminView view = repository.inspect(returned).join();
        bad += assertTrue(log, "listing is CANCELLED and records who pulled it",
                view != null && "CANCELLED".equals(view.status()) && PROBE_STAFF.equals(view.cancelledBy()));
        List<Claim> back = repository.claimsForListing(returned).join();
        bad += assertTrue(log, "the item went back to the seller",
                back.size() == 1 && back.getFirst().owner().equals(PROBE_SELLER)
                        && back.getFirst().reason() == Claim.Reason.CANCELLED);

        long taken = repository.insert(PROBE_SELLER, "probe-seller", sample, price,
                settings.payoutFor(price), expires, 99, 999).join();
        bad += assertTrue(log, "take pulls an active listing",
                repository.removeListing(taken, PROBE_STAFF, "probe-staff", true).join());
        List<Claim> confiscated = repository.claimsForListing(taken).join();
        bad += assertTrue(log, "the item went to staff, not the seller",
                confiscated.size() == 1 && confiscated.getFirst().owner().equals(PROBE_STAFF)
                        && confiscated.getFirst().reason() == Claim.Reason.ADMIN);

        // The case most likely to be wrong: a listing already resolved must not resolve again.
        bad += assertTrue(log, "removing the same listing twice refuses",
                !repository.removeListing(returned, PROBE_STAFF, "probe-staff", false).join());
        bad += assertTrue(log, "and left no second claim",
                repository.claimsForListing(returned).join().size() == 1);

        List<AuctionRepository.Entry> staffLog = repository.history(PROBE_STAFF, 100).join();
        bad += assertTrue(log, "both pulls wrote a REMOVED row naming the seller",
                staffLog.stream().filter(e -> "REMOVED".equals(e.kind())
                        && PROBE_SELLER.equals(e.counterparty())).count() == 2);

        bad += assertTrue(log, "inspect on a missing listing returns nothing",
                repository.inspect(999_999_999L).join() == null);
        log.accept("   note   admin lore and the non-admin view need a client; AH14 covers them.");
        return bad;
    }

    /** AH10: the log writes with the transaction that caused them, and the name folding. */
    private static int auditing(AuctionModule module, ItemStack sample, Consumer<String> log) {
        log.accept("-- AH10: the transaction log --");
        AuctionRepository repository = module.repository();
        EconomyService economy = module.economy();
        AuctionSettings settings = module.settings();
        BigDecimal price = new BigDecimal("100.00");
        Instant expires = Instant.now().plus(settings.listingDuration());
        int bad = 0;

        economy.setBalance(PROBE_BUYER, new BigDecimal("1000.00"));
        int before = repository.history(PROBE_SELLER, 500).join().size();

        long id = repository.insert(PROBE_SELLER, "probe-seller", sample, price,
                settings.payoutFor(price), expires, 99, 999).join();
        List<AuctionRepository.Entry> after = repository.history(PROBE_SELLER, 500).join();
        bad += assertTrue(log, "listing wrote one LISTED row", after.size() == before + 1
                && "LISTED".equals(after.getFirst().kind())
                && after.getFirst().listingId() == id);

        repository.buy(id, PROBE_BUYER, "probe-buyer", price, economy, 0L).join();
        List<AuctionRepository.Entry> buyerLog = repository.history(PROBE_BUYER, 500).join();
        AuctionRepository.Entry sold = buyerLog.isEmpty() ? null : buyerLog.getFirst();
        bad += assertTrue(log, "sale wrote a SOLD row naming both sides",
                sold != null && "SOLD".equals(sold.kind())
                        && PROBE_SELLER.equals(sold.counterparty())
                        && sold.price().compareTo(price) == 0);

        // The whole point of writing inside the transaction: a refused purchase leaves no trace.
        economy.setBalance(PROBE_BUYER, new BigDecimal("1.00"));
        long tooDear = repository.insert(PROBE_SELLER, "probe-seller", sample, price,
                settings.payoutFor(price), expires, 99, 999).join();
        int beforeRefusal = repository.history(PROBE_BUYER, 500).join().size();
        repository.buy(tooDear, PROBE_BUYER, "probe-buyer", price, economy, 0L).join();
        bad += assertTrue(log, "a rolled-back purchase logs nothing",
                repository.history(PROBE_BUYER, 500).join().size() == beforeRefusal);

        int beforeCancel = repository.history(PROBE_SELLER, 500).join().size();
        repository.cancel(tooDear, PROBE_SELLER).join();
        List<AuctionRepository.Entry> cancelled = repository.history(PROBE_SELLER, 500).join();
        bad += assertTrue(log, "cancelling wrote a CANCELLED row",
                cancelled.size() == beforeCancel + 1 && "CANCELLED".equals(cancelled.getFirst().kind()));

        long doomed = repository.insert(PROBE_SELLER, "probe-seller", sample, price,
                settings.payoutFor(price), expires, 99, 999).join();
        repository.expireNow(doomed).join();
        repository.expireDue(50).join();
        List<AuctionRepository.Entry> expired = repository.history(PROBE_SELLER, 500).join();
        // Not getFirst(): buying() leaves a due listing behind, so one sweep writes two rows sharing
        // a created_at, and which of them takes the higher id is unspecified.
        bad += assertTrue(log, "the sweep wrote an EXPIRED row",
                expired.stream().anyMatch(e -> "EXPIRED".equals(e.kind()) && e.listingId() == doomed));

        bad += names(log);
        bad += guard(module, sample, log);
        return bad;
    }

    /** Name folding. Over-blocking is the failure mode nobody reports, so innocent names are checked too. */
    private static int names(Consumer<String> log) {
        log.accept("-- AH10: blocked-name folding --");
        Set<String> blocked = Set.of("slur");
        int bad = 0;
        for (String evasion : List.of("slur", "SLUR", "\uff53\uff4c\uff55\uff52", "s l u r", "s-l-u-r",
                "sllluuur", "\u0455lur", "a slur sword")) {
            bad += assertTrue(log, "refused: '" + evasion + "'",
                    ItemGuard.check(named(evasion), Set.of(), blocked) != null);
        }
        for (String innocent : List.of("Excalibur", "Sword of Truth", "Sluice Gate Key", "")) {
            bad += assertTrue(log, "allowed: '" + innocent + "'",
                    ItemGuard.check(named(innocent), Set.of(), blocked) == null);
        }
        return bad;
    }

    /** The alt-trading guard reads the log and reports, and must not fire below the threshold. */
    private static int guard(AuctionModule module, ItemStack sample, Consumer<String> log) {
        log.accept("-- AH10: alt-trading guard --");
        AuctionRepository repository = module.repository();
        EconomyService economy = module.economy();
        AuctionSettings settings = module.settings();
        BigDecimal price = new BigDecimal("10.00");
        economy.setBalance(PROBE_BUYER, new BigDecimal("100000.00"));

        AuctionRepository.Pair start = repository.pairActivity(
                PROBE_BUYER, PROBE_SELLER, settings.altGuardWindow()).join();
        int bad = assertTrue(log, "guard sees the earlier sale (" + start.trades() + ")", start.trades() >= 1);
        bad += assertTrue(log, "below threshold, not flagged yet",
                start.trades() < settings.altGuardTrades()
                        || start.total().compareTo(settings.altGuardValue()) >= 0);

        for (int i = start.trades(); i < settings.altGuardTrades(); i++) {
            long id = repository.insert(PROBE_SELLER, "probe-seller", sample, price,
                    settings.payoutFor(price), Instant.now().plus(settings.listingDuration()), 99, 999).join();
            repository.buy(id, PROBE_BUYER, "probe-buyer", price, economy, 0L).join();
        }
        AuctionRepository.Pair now = repository.pairActivity(
                PROBE_BUYER, PROBE_SELLER, settings.altGuardWindow()).join();
        bad += assertTrue(log, "guard trips at the threshold (" + now.trades() + " >= "
                + settings.altGuardTrades() + ")", now.trades() >= settings.altGuardTrades());

        List<AuctionRepository.Pair> busiest = repository.busiestPairs(settings.altGuardWindow(), 10).join();
        bad += assertTrue(log, "the pair shows in the staff report",
                busiest.stream().anyMatch(p -> p.buyer().equals(PROBE_BUYER)
                        && p.seller().equals(PROBE_SELLER) && p.trades() == now.trades()));
        return bad;
    }

    /** AH6: the purchase transaction, and above all that a loser of the race is never charged. */
    private static int buying(AuctionModule module, ItemStack sample, Consumer<String> log) {
        log.accept("-- repository: the buy transaction --");
        AuctionRepository repository = module.repository();
        EconomyService economy = module.economy();
        AuctionSettings settings = module.settings();
        BigDecimal price = new BigDecimal("100.00");
        Instant expires = Instant.now().plus(settings.listingDuration());
        int bad = 0;

        economy.setBalance(PROBE_BUYER, new BigDecimal("1000.00"));
        economy.setBalance(PROBE_SELLER, BigDecimal.ZERO);

        long id = repository.insert(PROBE_SELLER, "probe-seller", sample, price,
                settings.payoutFor(price), expires, 99, 999).join();
        AuctionRepository.Sale sale = repository.buy(id, PROBE_BUYER, "probe-buyer", price, economy, 0L).join();
        bad += assertTrue(log, "a clean purchase sells", sale.sold());
        bad += assertTrue(log, "payout is the frozen seller_payout", sale.sold()
                && sale.payout().compareTo(price) == 0);
        economy.refresh(PROBE_BUYER);
        settle();
        bad += assertTrue(log, "buyer charged exactly once (" + economy.balance(PROBE_BUYER) + ")",
                economy.balance(PROBE_BUYER).compareTo(new BigDecimal("900.00")) == 0);
        bad += assertTrue(log, "buyer's item claim holds the listed stack",
                repository.claims(PROBE_BUYER, 5).join().stream()
                        .anyMatch(c -> c.item() != null && c.item().isSimilar(sample)
                                && c.item().getAmount() == sample.getAmount()));

        bad += assertTrue(log, "a second buy of the same listing is refused",
                repository.buy(id, PROBE_BUYER, "probe-buyer", price, economy, 0L).join().outcome()
                        == AuctionRepository.Purchase.GONE);

        // #133: no claim delay means the payout lands in the seller's balance inside the purchase.
        bad += assertTrue(log, "the sale reports the seller as paid", sale.sold() && sale.paid());
        economy.refresh(PROBE_SELLER);
        settle();
        bad += assertTrue(log, "seller paid exactly once (" + economy.balance(PROBE_SELLER) + ")",
                economy.balance(PROBE_SELLER).compareTo(price) == 0);
        bad += assertTrue(log, "no money claim is left in the seller's mailbox",
                repository.claims(PROBE_SELLER, 5).join().stream().noneMatch(Claim::isMoney));

        long held = repository.insert(PROBE_SELLER, "probe-seller", sample, price,
                settings.payoutFor(price), expires, 99, 999).join();
        AuctionRepository.Sale delayed = repository.buy(held, PROBE_BUYER, "probe-buyer", price, economy, 3600L).join();
        long payoutClaim = repository.claims(PROBE_SELLER, 5).join().stream()
                .filter(Claim::isMoney).mapToLong(Claim::id).findFirst().orElse(-1L);
        bad += assertTrue(log, "a claim delay holds the payout in the mailbox instead",
                delayed.sold() && !delayed.paid() && payoutClaim > 0);
        bad += assertTrue(log, "a held payout cannot be collected early",
                payoutClaim > 0 && repository.claimMoney(payoutClaim, PROBE_SELLER, economy).join() == null);

        long expired = repository.insert(PROBE_SELLER, "probe-seller", sample, price,
                settings.payoutFor(price), expires, 99, 999).join();
        repository.expireNow(expired).join();
        bad += assertTrue(log, "an expired listing cannot be bought",
                repository.buy(expired, PROBE_BUYER, "probe-buyer", price, economy, 0L).join().outcome()
                        == AuctionRepository.Purchase.GONE);

        economy.setBalance(PROBE_BUYER, new BigDecimal("1.00"));
        long tooDear = repository.insert(PROBE_SELLER, "probe-seller", sample, price,
                settings.payoutFor(price), expires, 99, 999).join();
        bad += assertTrue(log, "a purchase beyond the balance is refused",
                repository.buy(tooDear, PROBE_BUYER, "probe-buyer", price, economy, 0L).join().outcome()
                        == AuctionRepository.Purchase.INSUFFICIENT_FUNDS);
        bad += assertTrue(log, "the refused listing is still buyable",
                repository.byId(tooDear).join().status() == Listing.Status.ACTIVE);
        economy.refresh(PROBE_BUYER);
        settle();
        bad += assertTrue(log, "a refused purchase costs nothing (" + economy.balance(PROBE_BUYER) + ")",
                economy.balance(PROBE_BUYER).compareTo(new BigDecimal("1.00")) == 0);

        bad += race(module, sample, log);
        log.accept("   note   self-purchase, combat and full-inventory refusals need a Player; AH14 covers them.");
        return bad;
    }

    /** The case AH6 exists for: many clicks, one listing, and no loser out of pocket. */
    private static int race(AuctionModule module, ItemStack sample, Consumer<String> log) {
        AuctionRepository repository = module.repository();
        EconomyService economy = module.economy();
        AuctionSettings settings = module.settings();
        BigDecimal price = new BigDecimal("100.00");
        economy.setBalance(PROBE_BUYER, new BigDecimal("1000.00"));

        long id = repository.insert(PROBE_SELLER, "probe-seller", sample, price,
                settings.payoutFor(price), Instant.now().plus(settings.listingDuration()), 99, 999).join();

        int threads = 8;
        AtomicInteger won = new AtomicInteger();
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            Thread worker = new Thread(() -> {
                try {
                    go.await();
                    if (repository.buy(id, PROBE_BUYER, "probe-buyer", price, economy, 0L).join().sold()) {
                        won.incrementAndGet();
                    }
                } catch (Exception ignored) {
                    // A thrown buy counts as a loss, the safe direction for this assertion.
                } finally {
                    done.countDown();
                }
            }, "buy-race-" + i);
            worker.setDaemon(true);
            worker.start();
        }
        go.countDown();
        try {
            done.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        economy.refresh(PROBE_BUYER);
        settle();

        int bad = assertTrue(log, threads + " buyers, exactly 1 winner (got " + won.get() + ")", won.get() == 1);
        bad += assertTrue(log, "charged once, not " + threads + " times (" + economy.balance(PROBE_BUYER) + ")",
                economy.balance(PROBE_BUYER).compareTo(new BigDecimal("900.00")) == 0);
        return bad;
    }

    /** economy.refresh is async by design; give it a moment before reading the cache. */
    private static void settle() {
        try {
            Thread.sleep(300L);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static int prices(Consumer<String> log) {
        log.accept("-- parsePrice --");
        int bad = 0;
        bad += price(log, "500", "500.00");
        bad += price(log, "2.5k", "2500.00");
        bad += price(log, "1m", "1000000.00");
        bad += price(log, "1b", "1000000000.00");
        bad += price(log, "1,000", "1000.00");
        bad += price(log, "  42.50  ", "42.50");
        bad += price(log, "2.555", null);
        bad += price(log, "0", null);
        bad += price(log, "-5", null);
        bad += price(log, "abc", null);
        bad += price(log, "", null);
        bad += price(log, "k", null);
        bad += price(log, "99999999999999", null);
        return bad;
    }

    private static int price(Consumer<String> log, String input, String expected) {
        BigDecimal actual = AuctionModule.parsePrice(input);
        String got = actual == null ? null : actual.toPlainString();
        boolean ok = expected == null ? got == null : expected.equals(got);
        log.accept(String.format("   %-6s '%s' -> %s", ok ? "ok" : "FAIL", input, got));
        return ok ? 0 : 1;
    }

    private static int items(Consumer<String> log) {
        log.accept("-- ItemGuard --");
        int bad = 0;
        bad += item(log, "air", new ItemStack(Material.AIR), "ah-sell-empty-hand");
        bad += item(log, "diamond", new ItemStack(Material.DIAMOND, 64), null);
        bad += item(log, "bedrock", new ItemStack(Material.BEDROCK), "ah-sell-blocked-item");
        bad += item(log, "shulker of diamonds", shulker(Material.DIAMOND), null);
        bad += item(log, "shulker hiding bedrock", shulker(Material.BEDROCK), "ah-sell-blocked-item");
        bad += item(log, "bundle hiding bedrock", bundle(Material.BEDROCK), "ah-sell-blocked-item");
        bad += item(log, "named with blocked word", named("a SLUR sword"), "ah-sell-blocked-name");
        bad += item(log, "named harmlessly", named("Excalibur"), null);
        bad += item(log, "oversized", oversized(), "ah-sell-too-big");
        return bad;
    }

    private static int item(Consumer<String> log, String label, ItemStack stack, String expected) {
        ItemGuard.Refusal refusal = ItemGuard.check(stack, BLOCKED, BLOCKED_NAMES);
        String got = refusal == null ? null : refusal.messageKey();
        boolean ok = expected == null ? got == null : expected.equals(got);
        int bytes = stack.getType().isAir() ? 0 : stack.serializeAsBytes().length;
        log.accept(String.format("   %-6s %-26s %6d B -> %s", ok ? "ok" : "FAIL", label, bytes,
                got == null ? "allowed" : got + " (" + refusal.detail() + ")"));
        return ok ? 0 : 1;
    }

    private static int locks(Consumer<String> log) {
        log.accept("-- ActionLock --");
        int bad = 0;
        ActionLock lock = new ActionLock(10_000L);
        UUID player = UUID.randomUUID();
        bad += assertTrue(log, "first acquire", lock.acquire(player));
        bad += assertTrue(log, "second refused", !lock.acquire(player));
        bad += assertTrue(log, "other player free", lock.acquire(UUID.randomUUID()));
        lock.release(player);
        bad += assertTrue(log, "acquire after release", lock.acquire(player));

        ActionLock expiring = new ActionLock(0L);
        UUID stuck = UUID.randomUUID();
        expiring.acquire(stuck);
        bad += assertTrue(log, "stale lock self-heals", expiring.acquire(stuck));
        return bad;
    }

    private static int assertTrue(Consumer<String> log, String label, boolean condition) {
        log.accept(String.format("   %-6s %s", condition ? "ok" : "FAIL", label));
        return condition ? 0 : 1;
    }

    // --- fixtures ---

    private static ItemStack shulker(Material inside) {
        ItemStack stack = new ItemStack(Material.SHULKER_BOX);
        BlockStateMeta meta = (BlockStateMeta) stack.getItemMeta();
        Container container = (Container) meta.getBlockState();
        container.getInventory().addItem(new ItemStack(inside));
        meta.setBlockState(container);
        stack.setItemMeta(meta);
        return stack;
    }

    private static ItemStack bundle(Material inside) {
        ItemStack stack = new ItemStack(Material.BUNDLE);
        BundleMeta meta = (BundleMeta) stack.getItemMeta();
        meta.setItems(List.of(new ItemStack(inside)));
        stack.setItemMeta(meta);
        return stack;
    }

    private static ItemStack named(String name) {
        ItemStack stack = new ItemStack(Material.DIAMOND_SWORD);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text(name));
        stack.setItemMeta(meta);
        return stack;
    }

    /**
     * Past the 64 KB decode ceiling. Bukkit caps lore at 256 lines but not their length, so the
     * padding goes sideways. It has to be incompressible: the NBT form is gzipped, and 256 copies
     * of one string come back under a kilobyte. A shulker of written books gets there in real hands.
     */
    private static ItemStack oversized() {
        ItemStack stack = new ItemStack(Material.PAPER);
        ItemMeta meta = stack.getItemMeta();
        List<Component> lore = new ArrayList<>();
        long seed = 20260807L;
        for (int line = 0; line < 256; line++) {
            StringBuilder noise = new StringBuilder(600);
            for (int i = 0; i < 600; i++) {
                seed = seed * 6364136223846793005L + 1442695040888963407L;
                noise.append((char) ('a' + (int) ((seed >>> 33) % 26)));
            }
            lore.add(Component.text(noise.toString()));
        }
        meta.lore(lore);
        stack.setItemMeta(meta);
        return stack;
    }
}
