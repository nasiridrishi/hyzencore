package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.storage.Database;
import com.hyzensmp.core.util.ItemCodec;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.inventory.ItemStack;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.regex.Pattern;

/**
 * Every auction query. Nothing else in the package imports {@code java.sql}.
 *
 * <p>All methods are asynchronous because {@link Database} only offers futures. Callbacks resolve on
 * the async pool, so anything that then touches a player must hop with {@code Schedulers.entity}.
 *
 * <p>The partial indexes are declared {@code WHERE status = 'ACTIVE'}, so every query below repeats
 * that literal rather than binding it. A bound parameter cannot be matched against a partial index
 * under a generic plan and silently becomes a sequential scan.
 */
public final class AuctionRepository {

    /**
     * Browse orderings. All four ride the two existing partial indexes, since Postgres scans a btree
     * backwards as happily as forwards: {@code (price, id)} serves both price directions and
     * {@code (created_at DESC, id DESC)} both time directions.
     */
    public enum Sort {
        PRICE_ASC("AND (price, id) > (?, ?) ", "ORDER BY price, id", true),
        PRICE_DESC("AND (price, id) < (?, ?) ", "ORDER BY price DESC, id DESC", true),
        NEWEST("AND (created_at, id) < (?, ?) ", "ORDER BY created_at DESC, id DESC", false),
        OLDEST("AND (created_at, id) > (?, ?) ", "ORDER BY created_at, id", false);

        private final String keyset;
        private final String order;
        private final boolean byPrice;

        Sort(String keyset, String order, boolean byPrice) {
            this.keyset = keyset;
            this.order = order;
            this.byPrice = byPrice;
        }

        public Sort next() {
            return values()[(ordinal() + 1) % values().length];
        }
    }

    /**
     * Where the next page resumes. Taken from the last row the query returned rather than the last
     * one that decoded, so a window of nothing but unreadable rows still advances.
     */
    public record Cursor(long id, BigDecimal price, Instant createdAt) { }

    /**
     * One page. {@code more} is decided by the raw row count against the limit, not by how many rows
     * survived decoding, or a single corrupt row would look like the end of the listings.
     */
    public record Page(List<Listing> listings, Cursor next, boolean more) { }

    /** An item type with live listings, for the browse filter. */
    public record TypeCount(String itemType, int count) { }

    /** What a browse is narrowed to: one item type, words of a custom name, or one seller (by uuid, else by name). */
    public record Filter(String itemType, List<String> words, UUID seller, String sellerName, String label) {

        public static Filter type(String itemType) {
            return new Filter(itemType, List.of(), null, null, null);
        }

        /** {@code words} are already lower-cased; {@code query} is what the player typed, for display. */
        public static Filter named(List<String> words, String query) {
            return new Filter(null, List.copyOf(words), null, null, query);
        }

        public static Filter seller(UUID seller, String name) {
            return new Filter(null, List.of(), seller, name, name);
        }

        public boolean byName() {
            return itemType == null && !words.isEmpty();
        }

        public boolean bySeller() {
            return itemType == null && words.isEmpty();
        }

        // Each branch repeats a partial index's predicate literally: named and trigram on display_name, seller_active, seller_name.
        private String where() {
            if (itemType != null) {
                return "AND item_type = ? ";
            }
            if (!words.isEmpty()) {
                return "AND display_name IS NOT NULL " + "AND lower(display_name) LIKE ? ".repeat(words.size());
            }
            return seller != null ? "AND seller = ? " : "AND lower(seller_name) = ? ";
        }

        private int bind(PreparedStatement select, int index) throws SQLException {
            if (itemType != null) {
                select.setString(index++, itemType);
            } else if (!words.isEmpty()) {
                for (String word : words) {
                    select.setString(index++, "%" + word.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
                }
            } else if (seller != null) {
                select.setObject(index++, seller);
            } else {
                select.setString(index++, sellerName.toLowerCase(Locale.ROOT));
            }
            return index;
        }
    }

    /** What a player currently holds against each cap. Read only to explain a refused insert. */
    public record Caps(int activeListings, int unclaimed) { }

    /** The full listing row for staff, including the columns a browse page never needs. */
    public record AdminView(long id, UUID seller, String sellerName, String itemType, int amount,
                            String displayName, BigDecimal price, BigDecimal payout, String status,
                            Instant createdAt, Instant expiresAt, Instant soldAt, Instant cancelledAt,
                            Instant expiredAt, UUID buyer, String buyerName, UUID cancelledBy) { }

    /** One row of the auction log. Rides {@code (actor, created_at DESC)}. */
    public record Entry(String kind, UUID actor, UUID counterparty, Long listingId,
                        BigDecimal price, String itemKey, int amount, Instant createdAt) { }

    /** One of a seller's completed sales. */
    public record Sold(long listingId, String buyerName, BigDecimal price, BigDecimal payout,
                       String itemType, int amount, Instant soldAt) { }

    /** One buyer, one seller, and how much they have traded inside a window. */
    public record Pair(UUID buyer, UUID seller, int trades, BigDecimal total) { }

    /** Why a purchase did not happen, or {@code SOLD} when it did. */
    public enum Purchase { SOLD, GONE, INSUFFICIENT_FUNDS }

    /** The outcome of a purchase. Every field but {@code outcome} is null unless it sold. */
    /** {@code paid} is true when the payout went straight into the seller's balance (no claim delay). */
    public record Sale(Purchase outcome, long claimId, UUID seller, String sellerName,
                       BigDecimal payout, String itemType, int amount, boolean paid) {

        static Sale refused(Purchase outcome) {
            return new Sale(outcome, 0L, null, null, null, null, 0, false);
        }

        public boolean sold() {
            return outcome == Purchase.SOLD;
        }
    }

    private static final Pattern LEGACY_CODE = Pattern.compile("(?i)\u00a7[0-9a-fk-orx]");

    private static final String COLUMNS =
            "id, seller, seller_name, item, item_type, item_amount, display_name, price, "
                    + "seller_payout, status, created_at, expires_at, sold_at, cancelled_at, expired_at, buyer";

    private final HyzenCore plugin;
    private final Database database;

    // Bounded, so a table full of unreadable rows cannot fill the log or the heap.
    private final Set<Long> reportedCorrupt = Collections.synchronizedSet(new LinkedHashSet<>());

    AuctionRepository(HyzenCore plugin, Database database) {
        this.plugin = plugin;
        this.database = database;
    }

    // --- listings ---

    /**
     * Insert a listing, or complete with null if either cap is already reached. Both caps are
     * checked inside the statement: reading a count first loses to a double-clicked sell.
     */
    public CompletableFuture<Long> insert(UUID seller, String sellerName, ItemStack item,
                                          BigDecimal price, BigDecimal payout, Instant expiresAt,
                                          int listingCap, int mailboxCap) {
        byte[] bytes = ItemCodec.encode(item);
        String itemType = item.getType().getKey().toString();
        String displayName = plainName(item);
        return database.transaction(connection -> {
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO auction_listings (seller, seller_name, item, data_version, item_type, "
                            + "item_amount, display_name, price, seller_payout, expires_at) "
                            + "SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ? WHERE "
                            + "(SELECT count(*) FROM auction_listings WHERE seller = ? AND status = 'ACTIVE') < ? "
                            + "AND (SELECT count(*) FROM auction_claims WHERE owner = ? AND claimed_at IS NULL) < ? "
                            + "RETURNING id")) {
                insert.setObject(1, seller);
                insert.setString(2, sellerName);
                insert.setBytes(3, bytes);
                insert.setInt(4, Bukkit.getUnsafe().getDataVersion());
                insert.setString(5, itemType);
                insert.setInt(6, item.getAmount());
                insert.setString(7, displayName);
                insert.setBigDecimal(8, price);
                insert.setBigDecimal(9, payout);
                insert.setTimestamp(10, Timestamp.from(expiresAt));
                insert.setObject(11, seller);
                insert.setInt(12, listingCap);
                insert.setObject(13, seller);
                insert.setInt(14, mailboxCap);
                Long id;
                try (ResultSet rows = insert.executeQuery()) {
                    id = rows.next() ? rows.getLong(1) : null;
                }
                if (id != null) {
                    log(connection, "LISTED", seller, null, id, price, itemType, item.getAmount());
                }
                return id;
            }
        });
    }

    /**
     * One page, keyset-paginated. Pass a null cursor for the first page, then {@link Page#next} from
     * the page before. Keyset rather than OFFSET: at a million rows page 100 by OFFSET measured
     * 20 ms at p95 while the keyset form stays flat.
     *
     * <p>{@code filter} is optional and pushed into SQL rather than filtered afterwards, so a page
     * cannot come back nearly empty; a type rides {@code (item_type, price, id)}.
     */
    public CompletableFuture<Page> browse(Sort sort, Filter filter, Cursor cursor, int limit) {
        String keyset = cursor == null ? "" : sort.keyset;
        String narrow = filter == null ? "" : filter.where();
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM auction_listings "
                            + "WHERE status = 'ACTIVE' AND expires_at > now() " + narrow + keyset
                            + sort.order + " LIMIT ?")) {
                int index = filter == null ? 1 : filter.bind(select, 1);
                if (cursor != null) {
                    if (sort.byPrice) {
                        select.setBigDecimal(index++, cursor.price());
                    } else {
                        select.setTimestamp(index++, Timestamp.from(cursor.createdAt()));
                    }
                    select.setLong(index++, cursor.id());
                }
                select.setInt(index, limit);
                return page(select, limit);
            }
        });
    }

    /** Item types with live listings, most-listed first. Drives the browse filter menu. */
    public CompletableFuture<List<TypeCount>> distinctTypes(int limit) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT item_type, count(*) AS listings FROM auction_listings "
                            + "WHERE status = 'ACTIVE' AND expires_at > now() "
                            + "GROUP BY item_type ORDER BY listings DESC, item_type LIMIT ?")) {
                select.setInt(1, limit);
                List<TypeCount> out = new ArrayList<>();
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        out.add(new TypeCount(rows.getString("item_type"), rows.getInt("listings")));
                    }
                }
                return out;
            }
        });
    }

    /** How many live listings carry a custom name holding every word, counted no further than {@code cap}. */
    public CompletableFuture<Integer> namedCount(List<String> words, int cap) {
        Filter filter = Filter.named(words, null);
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT count(*) FROM (SELECT 1 FROM auction_listings "
                            + "WHERE status = 'ACTIVE' AND expires_at > now() " + filter.where()
                            + "LIMIT ?) hits")) {
                select.setInt(filter.bind(select, 1), cap);
                try (ResultSet rows = select.executeQuery()) {
                    return rows.next() ? rows.getInt(1) : 0;
                }
            }
        });
    }

    /** Whether migration 019 managed to build the trigram index; without pg_trgm it cannot. */
    public CompletableFuture<Boolean> nameIndexed() {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT 1 FROM pg_indexes WHERE indexname = 'auction_listings_name_trgm'");
                 ResultSet rows = select.executeQuery()) {
                return rows.next();
            }
        });
    }

    /**
     * Sell a listing to {@code buyer}: the listing flip, the debit, the seller's payout and the
     * buyer's item, in one transaction. The guard is the WHERE clause, so two players clicking the
     * same listing in the same tick both run this and exactly one affects a row.
     *
     * <p>Returns the {@link Sale} on success. On any refusal the whole thing rolls back, so a loser
     * is never charged.
     */
    public CompletableFuture<Sale> buy(long id, UUID buyer, String buyerName,
                                       BigDecimal price, EconomyService economy, long payoutDelaySeconds) {
        return database.transaction(connection -> {
            UUID seller;
            String sellerName;
            BigDecimal payout;
            byte[] item;
            int dataVersion;
            String itemType;
            int amount;
            String displayName;
            try (PreparedStatement sell = connection.prepareStatement(
                    "UPDATE auction_listings SET status = 'SOLD', buyer = ?, buyer_name = ?, sold_at = now() "
                            + "WHERE id = ? AND status = 'ACTIVE' AND expires_at > now() "
                            + "RETURNING seller, seller_name, seller_payout, item, data_version, "
                            + "item_type, item_amount, display_name")) {
                sell.setObject(1, buyer);
                sell.setString(2, buyerName);
                sell.setLong(3, id);
                try (ResultSet rows = sell.executeQuery()) {
                    if (!rows.next()) {
                        // Safe to return: nothing matched, so there is nothing to undo.
                        return Sale.refused(Purchase.GONE);
                    }
                    seller = UUID.fromString(rows.getString("seller"));
                    sellerName = rows.getString("seller_name");
                    payout = rows.getBigDecimal("seller_payout");
                    item = rows.getBytes("item");
                    dataVersion = rows.getInt("data_version");
                    itemType = rows.getString("item_type");
                    amount = rows.getInt("item_amount");
                    displayName = rows.getString("display_name");
                }
            }

            boolean paid = payoutDelaySeconds <= 0;
            // Balance rows are locked in UUID order, so two players buying from each other at once
            // cannot each hold the row the other needs.
            boolean buyerFirst = !paid || buyer.compareTo(seller) < 0;
            if (buyerFirst) {
                debitBuyer(connection, economy, buyer, price);
            }
            if (paid && economy.credit(connection, seller, payout) != EconomyService.Result.OK) {
                throw new SQLException("could not pay seller " + seller + " for listing " + id);
            }
            if (!buyerFirst) {
                debitBuyer(connection, economy, buyer, price);
            }

            moneyClaim(connection, seller, sellerName, id, payout, payoutDelaySeconds, paid);
            long claimId = itemClaim(connection, buyer, buyerName, id, item, dataVersion,
                    itemType, amount, displayName);
            log(connection, "SOLD", buyer, seller, id, price, itemType, amount);
            return new Sale(Purchase.SOLD, claimId, seller, sellerName, payout, itemType, amount, paid);
        }).exceptionally(error -> {
            Throwable cause = error instanceof CompletionException ? error.getCause() : error;
            if (cause instanceof Refused refused) {
                return Sale.refused(refused.outcome);
            }
            throw error instanceof CompletionException wrapped ? wrapped : new CompletionException(error);
        });
    }

    /** Sales the seller has now been told about live, so the join summary skips them. */
    public CompletableFuture<Void> markSellerNotified(long listingId) {
        return database.transaction(connection -> {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE auction_listings SET seller_notified_at = now() "
                            + "WHERE id = ? AND seller_notified_at IS NULL")) {
                update.setLong(1, listingId);
                update.executeUpdate();
                return null;
            }
        });
    }

    public record Untold(int sales, BigDecimal total) { }

    /**
     * What sold while the seller was away, stamped as told in the same statement, so two joins racing
     * (or a crash after reading) can never report the same sale twice.
     */
    public CompletableFuture<Untold> takeUntoldSales(UUID seller) {
        return database.transaction(connection -> {
            try (PreparedStatement update = connection.prepareStatement(
                    "WITH told AS (UPDATE auction_listings SET seller_notified_at = now() "
                            + "WHERE seller = ? AND status = 'SOLD' AND seller_notified_at IS NULL "
                            + "RETURNING seller_payout) "
                            + "SELECT count(*), coalesce(sum(seller_payout), 0) FROM told")) {
                update.setObject(1, seller);
                try (ResultSet rows = update.executeQuery()) {
                    rows.next();
                    return new Untold(rows.getInt(1), rows.getBigDecimal(2));
                }
            }
        });
    }

    /** Must throw, not return: the listing is already flipped and a normal return commits. */
    private static void debitBuyer(Connection connection, EconomyService economy, UUID buyer, BigDecimal price)
            throws SQLException {
        if (economy.debit(connection, buyer, price) != EconomyService.Result.OK) {
            throw new Refused(Purchase.INSUFFICIENT_FUNDS);
        }
    }

    /** A refusal that has to roll the transaction back rather than commit what it already did. */
    private static final class Refused extends SQLException {
        private final transient Purchase outcome;

        Refused(Purchase outcome) {
            super("purchase refused: " + outcome);
            this.outcome = outcome;
        }
    }

    /** One listing by id, for {@code /ah buy <id>} where no browse page supplied it. */
    public CompletableFuture<Listing> byId(long id) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM auction_listings WHERE id = ?")) {
                select.setLong(1, id);
                try (ResultSet rows = select.executeQuery()) {
                    return rows.next() ? Listing.from(rows) : null;
                }
            }
        });
    }

    public CompletableFuture<List<Listing>> bySeller(UUID seller, int limit) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM auction_listings "
                            + "WHERE seller = ? AND status = 'ACTIVE' ORDER BY created_at DESC LIMIT ?")) {
                select.setObject(1, seller);
                select.setInt(2, limit);
                return collect(select);
            }
        });
    }

    /**
     * Both cap counts in one round trip. {@link #insert} refuses without saying which cap stopped it,
     * and the two have opposite fixes, so this runs on the failure path to pick the right message.
     */
    public CompletableFuture<Caps> caps(UUID player) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT (SELECT count(*) FROM auction_listings WHERE seller = ? AND status = 'ACTIVE') AS listings, "
                            + "(SELECT count(*) FROM auction_claims WHERE owner = ? AND claimed_at IS NULL) AS unclaimed")) {
                select.setObject(1, player);
                select.setObject(2, player);
                try (ResultSet rows = select.executeQuery()) {
                    return rows.next() ? new Caps(rows.getInt("listings"), rows.getInt("unclaimed")) : new Caps(0, 0);
                }
            }
        });
    }

    public CompletableFuture<Integer> countActive(UUID seller) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT count(*) FROM auction_listings WHERE seller = ? AND status = 'ACTIVE'")) {
                select.setObject(1, seller);
                try (ResultSet rows = select.executeQuery()) {
                    return rows.next() ? rows.getInt(1) : 0;
                }
            }
        });
    }

    /** Cancel an active listing and mail the item back, in one transaction. False if not cancellable. */
    public CompletableFuture<Boolean> cancel(long id, UUID seller) {
        return database.transaction(connection -> {
            try (PreparedStatement update = connection.prepareStatement(
                    "WITH gone AS ("
                            + "UPDATE auction_listings SET status = 'CANCELLED', cancelled_at = now() "
                            + "WHERE id = ? AND seller = ? AND status = 'ACTIVE' "
                            + "RETURNING id, seller, seller_name, item, data_version, item_type, "
                            + "item_amount, display_name, price), "
                            + "mailed AS ("
                            + "INSERT INTO auction_claims (owner, owner_name, kind, reason, listing_id, item, "
                            + "data_version, item_type, item_amount, display_name) "
                            + "SELECT seller, seller_name, 'ITEM', 'CANCELLED', id, item, data_version, "
                            + "item_type, item_amount, display_name FROM gone "
                            + "ON CONFLICT DO NOTHING) "
                            + "INSERT INTO hyzen_auction_log (kind, actor, listing_id, price, item_key, item_amount) "
                            + "SELECT 'CANCELLED', seller, id, price, item_type, item_amount FROM gone "
                            + "RETURNING id")) {
                update.setLong(1, id);
                update.setObject(2, seller);
                try (ResultSet rows = update.executeQuery()) {
                    return rows.next();
                }
            }
        });
    }

    /** Backdate a listing so the next sweep picks it up. Test hook: a 24h wait is not testable. */
    public CompletableFuture<Boolean> expireNow(long id) {
        return database.transaction(connection -> {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE auction_listings SET expires_at = now() WHERE id = ? AND status = 'ACTIVE'")) {
                update.setLong(1, id);
                return update.executeUpdate() > 0;
            }
        });
    }

    /** Rows whose item bytes cannot be decoded. Admin probe, deliberately a full scan. */
    public CompletableFuture<Integer> corruptCount() {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT id, item FROM auction_listings WHERE status = 'ACTIVE'");
                 ResultSet rows = select.executeQuery()) {
                int bad = 0;
                while (rows.next()) {
                    if (ItemCodec.decode(rows.getBytes("item")) == null) {
                        bad++;
                    }
                }
                return bad;
            }
        });
    }

    // --- claims ---

    public CompletableFuture<List<Claim>> claims(UUID owner, int limit) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT id, owner, amount, item, item_type, item_amount, reason, listing_id, created_at, ready_at "
                            + "FROM auction_claims WHERE owner = ? AND claimed_at IS NULL ORDER BY id LIMIT ?")) {
                select.setObject(1, owner);
                select.setInt(2, limit);
                List<Claim> out = new ArrayList<>();
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        out.add(Claim.from(rows));
                    }
                }
                return out;
            }
        });
    }

    public CompletableFuture<Integer> countUnclaimed(UUID owner) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT count(*) FROM auction_claims WHERE owner = ? AND claimed_at IS NULL")) {
                select.setObject(1, owner);
                try (ResultSet rows = select.executeQuery()) {
                    return rows.next() ? rows.getInt(1) : 0;
                }
            }
        });
    }

    /**
     * Take exclusive ownership of a claim before handing it over, or null if someone already has.
     * Delivery then happens outside the transaction, so a crash leaves a reserved row that
     * {@link #resetStaleReservations} recovers rather than an item that simply vanished.
     */
    public CompletableFuture<Claim> reserveClaim(long claimId, UUID owner) {
        return database.transaction(connection -> {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE auction_claims SET claimed_at = now() WHERE id = ? AND owner = ? AND claimed_at IS NULL "
                            + "AND ready_at <= now() "
                            + "RETURNING id, owner, amount, item, item_type, item_amount, reason, listing_id, created_at, ready_at")) {
                update.setLong(1, claimId);
                update.setObject(2, owner);
                try (ResultSet rows = update.executeQuery()) {
                    return rows.next() ? Claim.from(rows) : null;
                }
            }
        });
    }

    /**
     * Consume a money claim and credit the balance in one transaction, closing the window AH3 had to
     * leave open. Returns the amount credited, or null if the claim was already gone.
     */
    public CompletableFuture<BigDecimal> claimMoney(long claimId, UUID owner, EconomyService economy) {
        return database.transaction(connection -> {
            BigDecimal amount;
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE auction_claims SET claimed_at = now(), credited_at = now() "
                            + "WHERE id = ? AND owner = ? AND claimed_at IS NULL AND kind = 'MONEY' "
                            + "AND ready_at <= now() "
                            + "RETURNING amount")) {
                update.setLong(1, claimId);
                update.setObject(2, owner);
                try (ResultSet rows = update.executeQuery()) {
                    if (!rows.next()) {
                        return null;
                    }
                    amount = rows.getBigDecimal("amount");
                }
            }
            EconomyService.Result credited = economy.credit(connection, owner, amount);
            if (credited != EconomyService.Result.OK) {
                // Rolls the claim flip back too, so the money is still there to collect.
                throw new SQLException("Could not credit claim " + claimId + ": " + credited);
            }
            return amount;
        });
    }

    /** Hand the claim back after a failed delivery. */
    public CompletableFuture<Void> releaseClaim(long claimId) {
        return database.transaction(connection -> {
            try (PreparedStatement update = connection.prepareStatement(
                    // Paid money or a delivered item must never become collectable again.
                    "UPDATE auction_claims SET claimed_at = NULL "
                            + "WHERE id = ? AND credited_at IS NULL AND delivered_at IS NULL")) {
                update.setLong(1, claimId);
                update.executeUpdate();
                return null;
            }
        });
    }

    /** The item is in the player's inventory: from here on the stale sweep must leave the row alone. */
    public CompletableFuture<Void> markDelivered(long claimId) {
        return database.transaction(connection -> {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE auction_claims SET delivered_at = now() WHERE id = ? AND delivered_at IS NULL")) {
                update.setLong(1, claimId);
                update.executeUpdate();
                return null;
            }
        });
    }

    /** A fresh claim not tied to any listing, used when a delivery fails after the reservation. */
    public CompletableFuture<Void> redeliver(UUID owner, ItemStack item) {
        byte[] bytes = ItemCodec.encode(item);
        String itemType = item.getType().getKey().toString();
        String displayName = plainName(item);
        return database.transaction(connection -> {
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO auction_claims (owner, kind, reason, item, data_version, item_type, "
                            + "item_amount, display_name) VALUES (?, 'ITEM', 'REDELIVERY', ?, ?, ?, ?, ?)")) {
                insert.setObject(1, owner);
                insert.setBytes(2, bytes);
                insert.setInt(3, Bukkit.getUnsafe().getDataVersion());
                insert.setString(4, itemType);
                insert.setInt(5, item.getAmount());
                if (displayName == null) {
                    insert.setNull(6, Types.VARCHAR);
                } else {
                    insert.setString(6, displayName);
                }
                insert.executeUpdate();
                return null;
            }
        });
    }

    // --- sweep ---

    /**
     * Expire due listings and mail each item back, as one statement so there is never an instant
     * where a listing is expired with no claim. Never decodes the item: bytes move server-side, so a
     * corrupt blob still expires instead of sticking ACTIVE forever.
     */
    public CompletableFuture<Integer> expireDue(int batch) {
        return database.transaction(connection -> {
            try (PreparedStatement sweep = connection.prepareStatement(
                    "WITH due AS ("
                            + "UPDATE auction_listings SET status = 'EXPIRED', expired_at = now() "
                            + "WHERE id IN (SELECT id FROM auction_listings "
                            + "WHERE status = 'ACTIVE' AND expires_at <= now() "
                            + "ORDER BY expires_at LIMIT ? FOR UPDATE SKIP LOCKED) "
                            + "RETURNING id, seller, seller_name, item, data_version, item_type, "
                            + "item_amount, display_name, price), "
                            + "mailed AS ("
                            + "INSERT INTO auction_claims (owner, owner_name, kind, reason, listing_id, item, "
                            + "data_version, item_type, item_amount, display_name) "
                            + "SELECT seller, seller_name, 'ITEM', 'EXPIRED', id, item, data_version, "
                            + "item_type, item_amount, display_name FROM due "
                            + "ON CONFLICT DO NOTHING) "
                            + "INSERT INTO hyzen_auction_log (kind, actor, listing_id, price, item_key, item_amount) "
                            + "SELECT 'EXPIRED', seller, id, price, item_type, item_amount FROM due")) {
                sweep.setInt(1, batch);
                return sweep.executeUpdate();
            }
        });
    }

    /** Return claims reserved by a session that died before delivering them. */
    public CompletableFuture<Integer> resetStaleReservations(Duration olderThan) {
        return database.transaction(connection -> {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE auction_claims SET claimed_at = NULL "
                            + "WHERE claimed_at IS NOT NULL AND delivered_at IS NULL AND kind = 'ITEM' "
                            + "AND claimed_at < now() - make_interval(secs => ?)")) {
                update.setDouble(1, olderThan.toSeconds());
                return update.executeUpdate();
            }
        });
    }

    /** Drops the item bytes of finished listings and delivered claims older than {@code days}; returns rows touched. */
    public CompletableFuture<Integer> stripRetired(int days, int batch) {
        return database.transaction(connection -> {
            int touched;
            try (PreparedStatement listings = connection.prepareStatement(
                    "UPDATE auction_listings SET item = NULL WHERE id IN (SELECT id FROM auction_listings "
                            + "WHERE status <> 'ACTIVE' AND item IS NOT NULL "
                            + "AND coalesce(sold_at, cancelled_at, expired_at) < now() - make_interval(days => ?) "
                            + "ORDER BY coalesce(sold_at, cancelled_at, expired_at) LIMIT ?)")) {
                listings.setInt(1, days);
                listings.setInt(2, batch);
                touched = listings.executeUpdate();
            }
            try (PreparedStatement claims = connection.prepareStatement(
                    "UPDATE auction_claims SET item = NULL WHERE id IN (SELECT id FROM auction_claims "
                            + "WHERE item IS NOT NULL AND delivered_at IS NOT NULL "
                            + "AND delivered_at < now() - make_interval(days => ?) ORDER BY delivered_at LIMIT ?)")) {
                claims.setInt(1, days);
                claims.setInt(2, batch);
                touched += claims.executeUpdate();
            }
            return touched;
        });
    }

    /** VACUUM cannot run inside a transaction, so this rides the autocommit read path. */
    public CompletableFuture<Void> vacuum() {
        return database.read(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("VACUUM (ANALYZE) auction_listings");
                statement.execute("VACUUM (ANALYZE) auction_claims");
            }
            return null;
        });
    }

    /**
     * Money claims consumed but never credited: the one window this design cannot close, because
     * the balance lives in memory and the claim lives in SQL. Reported so staff can repay by hand.
     */
    public CompletableFuture<List<String>> uncreditedMoney(Duration olderThan) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT id, owner, amount FROM auction_claims "
                            + "WHERE kind = 'MONEY' AND credited_at IS NULL AND claimed_at IS NOT NULL "
                            + "AND claimed_at < now() - make_interval(secs => ?)")) {
                select.setDouble(1, olderThan.toSeconds());
                List<String> out = new ArrayList<>();
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        out.add("claim=" + rows.getLong("id") + " player=" + rows.getString("owner")
                                + " amount=" + rows.getBigDecimal("amount").toPlainString());
                    }
                }
                return out;
            }
        });
    }

    // --- the log ---

    private void log(Connection connection, String kind, UUID actor, UUID counterparty, Long listingId,
                     BigDecimal price, String itemKey, int amount) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO hyzen_auction_log (kind, actor, counterparty, listing_id, price, item_key, item_amount) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            insert.setString(1, kind);
            insert.setObject(2, actor);
            insert.setObject(3, counterparty);
            if (listingId == null) {
                insert.setNull(4, Types.BIGINT);
            } else {
                insert.setLong(4, listingId);
            }
            insert.setBigDecimal(5, price);
            insert.setString(6, itemKey);
            insert.setInt(7, amount);
            insert.executeUpdate();
        }
    }

    /**
     * Staff pull of an active listing. {@code confiscate} sends the item to the staff member instead
     * of back to the seller, for something that must not re-enter circulation.
     */
    public CompletableFuture<Boolean> removeListing(long id, UUID staff, String staffName,
                                                    boolean confiscate) {
        String owner = confiscate ? "?, ?, 'ITEM', 'ADMIN'" : "seller, seller_name, 'ITEM', 'CANCELLED'";
        return database.transaction(connection -> {
            try (PreparedStatement update = connection.prepareStatement(
                    "WITH pulled AS ("
                            + "UPDATE auction_listings SET status = 'CANCELLED', cancelled_at = now(), "
                            + "cancelled_by = ? WHERE id = ? AND status = 'ACTIVE' "
                            + "RETURNING id, seller, seller_name, item, data_version, item_type, "
                            + "item_amount, display_name, price), "
                            + "mailed AS ("
                            + "INSERT INTO auction_claims (owner, owner_name, kind, reason, listing_id, item, "
                            + "data_version, item_type, item_amount, display_name) "
                            + "SELECT " + owner + ", id, item, data_version, item_type, item_amount, "
                            + "display_name FROM pulled ON CONFLICT DO NOTHING) "
                            + "INSERT INTO hyzen_auction_log (kind, actor, counterparty, listing_id, price, "
                            + "item_key, item_amount) "
                            + "SELECT 'REMOVED', ?, seller, id, price, item_type, item_amount FROM pulled "
                            + "RETURNING id")) {
                int index = 1;
                update.setObject(index++, staff);
                update.setLong(index++, id);
                if (confiscate) {
                    update.setObject(index++, staff);
                    update.setString(index++, staffName);
                }
                update.setObject(index, staff);
                try (ResultSet rows = update.executeQuery()) {
                    return rows.next();
                }
            }
        });
    }

    /** Everything about one listing, for {@code /ah admin inspect}. */
    public CompletableFuture<AdminView> inspect(long id) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT id, seller, seller_name, item_type, item_amount, display_name, price, "
                            + "seller_payout, status, created_at, expires_at, sold_at, cancelled_at, "
                            + "expired_at, buyer, buyer_name, cancelled_by "
                            + "FROM auction_listings WHERE id = ?")) {
                select.setLong(1, id);
                try (ResultSet rows = select.executeQuery()) {
                    if (!rows.next()) {
                        return null;
                    }
                    return new AdminView(rows.getLong("id"),
                            UUID.fromString(rows.getString("seller")), rows.getString("seller_name"),
                            rows.getString("item_type"), rows.getInt("item_amount"),
                            rows.getString("display_name"), rows.getBigDecimal("price"),
                            rows.getBigDecimal("seller_payout"), rows.getString("status"),
                            Listing.instant(rows, "created_at"), Listing.instant(rows, "expires_at"),
                            Listing.instant(rows, "sold_at"), Listing.instant(rows, "cancelled_at"),
                            Listing.instant(rows, "expired_at"), Listing.uuid(rows, "buyer"),
                            rows.getString("buyer_name"), Listing.uuid(rows, "cancelled_by"));
                }
            }
        });
    }

    /** Rides the unique {@code (listing_id, reason)} index, so it never scans. */
    public CompletableFuture<List<Claim>> claimsForListing(long listingId) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT id, owner, amount, item, item_type, item_amount, reason, listing_id, created_at, ready_at "
                            + "FROM auction_claims WHERE listing_id = ? ORDER BY id")) {
                select.setLong(1, listingId);
                List<Claim> out = new ArrayList<>();
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        out.add(Claim.from(rows));
                    }
                }
                return out;
            }
        });
    }

    /** What a player has done in the auction house, newest first. Feeds AH11's history GUI. */
    /** A seller's sales, newest first. The log files a sale under the buyer, so they come from here. */
    public CompletableFuture<List<Sold>> sales(UUID seller, int limit) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT id, buyer_name, price, seller_payout, item_type, item_amount, sold_at "
                            + "FROM auction_listings WHERE seller = ? AND status = 'SOLD' "
                            + "ORDER BY sold_at DESC LIMIT ?")) {
                select.setObject(1, seller);
                select.setInt(2, limit);
                List<Sold> out = new ArrayList<>();
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        out.add(new Sold(rows.getLong("id"), rows.getString("buyer_name"),
                                rows.getBigDecimal("price"), rows.getBigDecimal("seller_payout"),
                                rows.getString("item_type"), rows.getInt("item_amount"),
                                rows.getTimestamp("sold_at").toInstant()));
                    }
                }
                return out;
            }
        });
    }

    public CompletableFuture<List<Entry>> history(UUID actor, int limit) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT kind, actor, counterparty, listing_id, price, item_key, item_amount, created_at "
                            + "FROM hyzen_auction_log WHERE actor = ? ORDER BY created_at DESC, id DESC LIMIT ?")) {
                select.setObject(1, actor);
                select.setInt(2, limit);
                List<Entry> out = new ArrayList<>();
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        String other = rows.getString("counterparty");
                        out.add(new Entry(rows.getString("kind"),
                                UUID.fromString(rows.getString("actor")),
                                other == null ? null : UUID.fromString(other),
                                rows.getObject("listing_id") == null ? null : rows.getLong("listing_id"),
                                rows.getBigDecimal("price"), rows.getString("item_key"),
                                rows.getInt("item_amount"), rows.getTimestamp("created_at").toInstant()));
                    }
                }
                return out;
            }
        });
    }

    /** How much one pair has traded recently, in one direction. Drives the alt-trading guard. */
    public CompletableFuture<Pair> pairActivity(UUID buyer, UUID seller, Duration window) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT count(*) AS trades, coalesce(sum(price), 0) AS total FROM hyzen_auction_log "
                            + "WHERE kind = 'SOLD' AND actor = ? AND counterparty = ? "
                            + "AND created_at > now() - make_interval(secs => ?)")) {
                select.setObject(1, buyer);
                select.setObject(2, seller);
                select.setDouble(3, window.toSeconds());
                try (ResultSet rows = select.executeQuery()) {
                    rows.next();
                    return new Pair(buyer, seller, rows.getInt("trades"), rows.getBigDecimal("total"));
                }
            }
        });
    }

    /** The busiest trading pairs in the window, for the staff report. */
    public CompletableFuture<List<Pair>> busiestPairs(Duration window, int limit) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT actor, counterparty, count(*) AS trades, sum(price) AS total "
                            + "FROM hyzen_auction_log WHERE kind = 'SOLD' "
                            + "AND created_at > now() - make_interval(secs => ?) "
                            + "GROUP BY actor, counterparty ORDER BY trades DESC, total DESC LIMIT ?")) {
                select.setDouble(1, window.toSeconds());
                select.setInt(2, limit);
                List<Pair> out = new ArrayList<>();
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        out.add(new Pair(UUID.fromString(rows.getString("actor")),
                                UUID.fromString(rows.getString("counterparty")),
                                rows.getInt("trades"), rows.getBigDecimal("total")));
                    }
                }
                return out;
            }
        });
    }

    // --- helpers ---

    /** Only sale proceeds are delayed. A returned item was never anyone else's to defraud. */
    /**
     * The payout row is written even when it was already paid, born claimed and credited: it keeps the
     * one-payout-per-listing unique index guarding against a second payout, and staff inspect reads it.
     */
    private void moneyClaim(Connection connection, UUID owner, String ownerName, long listingId,
                            BigDecimal amount, long delaySeconds, boolean paid) throws SQLException {
        String settled = paid ? "now()" : "NULL";
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO auction_claims (owner, owner_name, kind, reason, listing_id, amount, ready_at, "
                        + "claimed_at, credited_at) "
                        + "VALUES (?, ?, 'MONEY', 'SALE_PROCEEDS', ?, ?, now() + make_interval(secs => ?), "
                        + settled + ", " + settled + ")")) {
            insert.setObject(1, owner);
            insert.setString(2, ownerName);
            insert.setLong(3, listingId);
            insert.setBigDecimal(4, amount);
            insert.setLong(5, Math.max(0, delaySeconds));
            insert.executeUpdate();
        }
    }

    /** The bytes are copied straight across, so a listing nothing can decode still sells. */
    private long itemClaim(Connection connection, UUID owner, String ownerName, long listingId,
                           byte[] item, int dataVersion, String itemType, int amount,
                           String displayName) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO auction_claims (owner, owner_name, kind, reason, listing_id, item, "
                        + "data_version, item_type, item_amount, display_name) "
                        + "VALUES (?, ?, 'ITEM', 'PURCHASE', ?, ?, ?, ?, ?, ?) RETURNING id")) {
            insert.setObject(1, owner);
            insert.setString(2, ownerName);
            insert.setLong(3, listingId);
            insert.setBytes(4, item);
            insert.setInt(5, dataVersion);
            insert.setString(6, itemType);
            insert.setInt(7, amount);
            if (displayName == null) {
                insert.setNull(8, Types.VARCHAR);
            } else {
                insert.setString(8, displayName);
            }
            try (ResultSet rows = insert.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    /** As {@link #collect}, but tracking the raw row count and the resume point. See {@link Page}. */
    private Page page(PreparedStatement select, int limit) throws SQLException {
        List<Listing> out = new ArrayList<>();
        Cursor last = null;
        int raw = 0;
        try (ResultSet rows = select.executeQuery()) {
            while (rows.next()) {
                raw++;
                last = new Cursor(rows.getLong("id"), rows.getBigDecimal("price"),
                        rows.getTimestamp("created_at").toInstant());
                Listing listing = Listing.from(rows);
                if (listing == null) {
                    if (!Listing.retained(rows)) {
                        reportCorrupt(last.id());
                    }
                    continue;
                }
                out.add(listing);
            }
        }
        return new Page(out, last, raw == limit);
    }

    private List<Listing> collect(PreparedStatement select) throws SQLException {
        List<Listing> out = new ArrayList<>();
        try (ResultSet rows = select.executeQuery()) {
            while (rows.next()) {
                Listing listing = Listing.from(rows);
                if (listing == null) {
                    if (!Listing.retained(rows)) {
                        reportCorrupt(Listing.idOf(rows));
                    }
                    continue;
                }
                out.add(listing);
            }
        }
        return out;
    }

    private void reportCorrupt(long id) {
        if (reportedCorrupt.size() >= 100 || !reportedCorrupt.add(id)) {
            return;
        }
        plugin.getLogger().warning("Auction listing " + id + " has an item that cannot be decoded; skipping it.");
    }

    /**
     * Plain display name with control characters removed. Postgres rejects U+0000 in TEXT outright,
     * so an unsanitised anvil rename would abort the insert rather than degrade.
     */
    static String plainName(ItemStack item) {
        if (!item.hasItemMeta() || !item.getItemMeta().hasDisplayName()) {
            return null;
        }
        String plain = LEGACY_CODE.matcher(PlainTextComponentSerializer.plainText()
                .serialize(item.getItemMeta().displayName())).replaceAll("");
        StringBuilder clean = new StringBuilder(plain.length());
        plain.codePoints().filter(c -> c >= 0x20 || c == '\n').forEach(clean::appendCodePoint);
        String result = clean.toString().trim();
        if (result.isEmpty()) {
            return null;
        }
        return result.length() > 256 ? result.substring(0, 256) : result;
    }
}
