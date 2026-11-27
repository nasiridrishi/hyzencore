package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.storage.Database;
import com.hyzensmp.core.util.ItemCodec;
import org.bukkit.Bukkit;
import org.bukkit.inventory.ItemStack;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** Every buy order query. A separate engine from listings: its own tables, sharing only balances and the mailbox. */
final class OrderRepository {

    enum Outcome { OK, CAP, INSUFFICIENT_FUNDS, GONE, CHANGED, OWN }

    /** One stack bound for the buyer's mailbox, encoded on the seller's thread. */
    record Parcel(byte[] bytes, String itemType, int amount, String displayName) {

        static Parcel of(ItemStack stack) {
            return new Parcel(ItemCodec.encode(stack), stack.getType().getKey().toString(),
                    stack.getAmount(), AuctionRepository.plainName(stack));
        }
    }

    record Created(Outcome outcome, long id) { }

    record Filled(Outcome outcome, UUID buyer, String buyerName, BigDecimal paid, boolean complete) {

        static Filled refused(Outcome outcome) {
            return new Filled(outcome, null, null, null, false);
        }
    }

    record Ended(long id, UUID buyer, String itemType, BigDecimal refunded) { }

    private final Database database;

    OrderRepository(Database database) {
        this.database = database;
    }

    /** The insert and the debit share a transaction, so an order exists exactly when its money is held. */
    CompletableFuture<Created> create(UUID buyer, String buyerName, ItemStack template, BigDecimal unitPrice,
                                      int amount, Instant expiresAt, int cap, EconomyService economy) {
        byte[] bytes = ItemCodec.encode(template);
        String itemType = template.getType().getKey().toString();
        String key = OrderMatch.key(template);
        BigDecimal total = unitPrice.multiply(BigDecimal.valueOf(amount));
        return database.transaction(connection -> {
            long id;
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO hyzen_buy_orders (buyer, buyer_name, item_type, match_key, template, "
                            + "unit_price, total_amount, expires_at) "
                            + "SELECT ?, ?, ?, ?, ?, ?, ?, ? WHERE "
                            + "(SELECT count(*) FROM hyzen_buy_orders WHERE buyer = ? AND status = 'ACTIVE') < ? "
                            + "RETURNING id")) {
                insert.setObject(1, buyer);
                insert.setString(2, buyerName);
                insert.setString(3, itemType);
                insert.setString(4, key);
                insert.setBytes(5, bytes);
                insert.setBigDecimal(6, unitPrice);
                insert.setInt(7, amount);
                insert.setTimestamp(8, Timestamp.from(expiresAt));
                insert.setObject(9, buyer);
                insert.setInt(10, cap);
                try (ResultSet rows = insert.executeQuery()) {
                    if (!rows.next()) {
                        return new Created(Outcome.CAP, 0L);
                    }
                    id = rows.getLong(1);
                }
            }
            if (economy.debit(connection, buyer, total) != EconomyService.Result.OK) {
                throw new Refused(Outcome.INSUFFICIENT_FUNDS);
            }
            return new Created(Outcome.OK, id);
        }).exceptionally(error -> new Created(refusal(error), 0L));
    }

    /** All or nothing: a refused fill returns before writing, and the caller hands every parcel back. */
    CompletableFuture<Filled> fill(long orderId, UUID seller, int amount, List<Parcel> parcels,
                                   AuctionSettings settings, EconomyService economy) {
        return database.transaction(connection -> {
            UUID buyer;
            String buyerName;
            String itemType;
            BigDecimal unitPrice;
            int remaining;
            try (PreparedStatement lock = connection.prepareStatement(
                    "SELECT buyer, buyer_name, item_type, unit_price, total_amount - amount_delivered AS remaining "
                            + "FROM hyzen_buy_orders WHERE id = ? AND status = 'ACTIVE' AND expires_at > now() "
                            + "FOR UPDATE")) {
                lock.setLong(1, orderId);
                try (ResultSet rows = lock.executeQuery()) {
                    if (!rows.next()) {
                        return Filled.refused(Outcome.GONE);
                    }
                    buyer = UUID.fromString(rows.getString("buyer"));
                    buyerName = rows.getString("buyer_name");
                    itemType = rows.getString("item_type");
                    unitPrice = rows.getBigDecimal("unit_price");
                    remaining = rows.getInt("remaining");
                }
            }
            if (buyer.equals(seller)) {
                return Filled.refused(Outcome.OWN);
            }
            if (amount > remaining) {
                return Filled.refused(Outcome.CHANGED);
            }
            boolean complete = amount == remaining;
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE hyzen_buy_orders SET amount_delivered = amount_delivered + ?, "
                            + "status = CASE WHEN ? THEN 'FILLED' ELSE 'ACTIVE' END, "
                            + "ended_at = CASE WHEN ? THEN now() END WHERE id = ?")) {
                update.setInt(1, amount);
                update.setBoolean(2, complete);
                update.setBoolean(3, complete);
                update.setLong(4, orderId);
                update.executeUpdate();
            }
            BigDecimal paid = settings.payoutFor(unitPrice.multiply(BigDecimal.valueOf(amount)));
            if (economy.credit(connection, seller, paid) != EconomyService.Result.OK) {
                throw new SQLException("could not pay " + seller + " for order " + orderId);
            }
            for (Parcel parcel : parcels) {
                mail(connection, buyer, buyerName, orderId, parcel);
            }
            try (PreparedStatement log = connection.prepareStatement(
                    "INSERT INTO hyzen_buy_order_fills (order_id, seller, buyer, item_type, amount, paid) "
                            + "VALUES (?, ?, ?, ?, ?, ?)")) {
                log.setLong(1, orderId);
                log.setObject(2, seller);
                log.setObject(3, buyer);
                log.setString(4, itemType);
                log.setInt(5, amount);
                log.setBigDecimal(6, paid);
                log.executeUpdate();
            }
            return new Filled(Outcome.OK, buyer, buyerName, paid, complete);
        });
    }

    /** End an open order and refund what was never delivered, once. Null when there was nothing to cancel. */
    CompletableFuture<BigDecimal> cancel(long orderId, UUID buyer, EconomyService economy) {
        return database.transaction(connection -> {
            BigDecimal refund;
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE hyzen_buy_orders SET status = 'CANCELLED', ended_at = now(), "
                            + "refunded = unit_price * (total_amount - amount_delivered) "
                            + "WHERE id = ? AND buyer = ? AND status = 'ACTIVE' RETURNING refunded")) {
                update.setLong(1, orderId);
                update.setObject(2, buyer);
                try (ResultSet rows = update.executeQuery()) {
                    if (!rows.next()) {
                        return null;
                    }
                    refund = rows.getBigDecimal(1);
                }
            }
            if (economy.credit(connection, buyer, refund) != EconomyService.Result.OK) {
                throw new SQLException("could not refund order " + orderId + " to " + buyer);
            }
            return refund;
        });
    }

    /** Expire due orders and refund each buyer in the same transaction, so an order never ends unrefunded. */
    CompletableFuture<List<Ended>> expireDue(int batch, EconomyService economy) {
        return database.transaction(connection -> {
            List<Ended> ended = new ArrayList<>();
            try (PreparedStatement sweep = connection.prepareStatement(
                    "UPDATE hyzen_buy_orders SET status = 'EXPIRED', ended_at = now(), "
                            + "refunded = unit_price * (total_amount - amount_delivered) "
                            + "WHERE id IN (SELECT id FROM hyzen_buy_orders "
                            + "WHERE status = 'ACTIVE' AND expires_at <= now() "
                            + "ORDER BY expires_at LIMIT ? FOR UPDATE SKIP LOCKED) "
                            + "RETURNING id, buyer, item_type, refunded")) {
                sweep.setInt(1, batch);
                try (ResultSet rows = sweep.executeQuery()) {
                    while (rows.next()) {
                        ended.add(new Ended(rows.getLong("id"), UUID.fromString(rows.getString("buyer")),
                                rows.getString("item_type"), rows.getBigDecimal("refunded")));
                    }
                }
            }
            // Balance rows locked in UUID order, the same rule AuctionRepository.buy keeps.
            ended.sort(Comparator.comparing(Ended::buyer));
            for (Ended order : ended) {
                if (economy.credit(connection, order.buyer(), order.refunded()) != EconomyService.Result.OK) {
                    throw new SQLException("could not refund expired order " + order.id() + " to " + order.buyer());
                }
            }
            return ended;
        });
    }

    /** Deletes orders that ended more than {@code days} ago. Their items are in mailboxes already. */
    CompletableFuture<Integer> purgeEnded(int days, int batch) {
        return database.transaction(connection -> {
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM hyzen_buy_orders WHERE id IN (SELECT id FROM hyzen_buy_orders "
                            + "WHERE status <> 'ACTIVE' AND ended_at < now() - make_interval(days => ?) "
                            + "ORDER BY ended_at LIMIT ?)")) {
                delete.setInt(1, days);
                delete.setInt(2, batch);
                return delete.executeUpdate();
            }
        });
    }

    /** Open orders, best paying first. */
    CompletableFuture<List<BuyOrder>> open(int limit) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT " + BuyOrder.COLUMNS + " FROM hyzen_buy_orders "
                            + "WHERE status = 'ACTIVE' AND expires_at > now() ORDER BY unit_price DESC, id LIMIT ?")) {
                select.setInt(1, limit);
                return collect(select);
            }
        });
    }

    /** Everything the buyer still has on record, open or ended, newest first. */
    CompletableFuture<List<BuyOrder>> byBuyer(UUID buyer, int limit) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT " + BuyOrder.COLUMNS + " FROM hyzen_buy_orders WHERE buyer = ? "
                            + "ORDER BY created_at DESC, id DESC LIMIT ?")) {
                select.setObject(1, buyer);
                select.setInt(2, limit);
                return collect(select);
            }
        });
    }

    CompletableFuture<BuyOrder> byId(long id) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT " + BuyOrder.COLUMNS + " FROM hyzen_buy_orders WHERE id = ?")) {
                select.setLong(1, id);
                try (ResultSet rows = select.executeQuery()) {
                    return rows.next() ? BuyOrder.from(rows) : null;
                }
            }
        });
    }

    /** Test hook: seven days is not testable. */
    CompletableFuture<Boolean> expireNow(long id) {
        return database.transaction(connection -> {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE hyzen_buy_orders SET expires_at = now() WHERE id = ? AND status = 'ACTIVE'")) {
                update.setLong(1, id);
                return update.executeUpdate() > 0;
            }
        });
    }

    /** Test hook: moves an ended order's end back {@code days}, so the next sweep can delete it. */
    CompletableFuture<Boolean> backdateEnd(long id, int days) {
        return database.transaction(connection -> {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE hyzen_buy_orders SET ended_at = ended_at - make_interval(days => ?) "
                            + "WHERE id = ? AND status <> 'ACTIVE'")) {
                update.setInt(1, days);
                update.setLong(2, id);
                return update.executeUpdate() > 0;
            }
        });
    }

    private static void mail(Connection connection, UUID owner, String ownerName, long orderId, Parcel parcel)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO auction_claims (owner, owner_name, kind, reason, order_id, item, data_version, "
                        + "item_type, item_amount, display_name) VALUES (?, ?, 'ITEM', 'ORDER', ?, ?, ?, ?, ?, ?)")) {
            insert.setObject(1, owner);
            insert.setString(2, ownerName);
            insert.setLong(3, orderId);
            insert.setBytes(4, parcel.bytes());
            insert.setInt(5, Bukkit.getUnsafe().getDataVersion());
            insert.setString(6, parcel.itemType());
            insert.setInt(7, parcel.amount());
            if (parcel.displayName() == null) {
                insert.setNull(8, Types.VARCHAR);
            } else {
                insert.setString(8, parcel.displayName());
            }
            insert.executeUpdate();
        }
    }

    private static List<BuyOrder> collect(PreparedStatement select) throws SQLException {
        List<BuyOrder> out = new ArrayList<>();
        try (ResultSet rows = select.executeQuery()) {
            while (rows.next()) {
                BuyOrder order = BuyOrder.from(rows);
                if (order != null) {
                    out.add(order);
                }
            }
        }
        return out;
    }

    private static Outcome refusal(Throwable error) {
        Throwable cause = error instanceof CompletionException ? error.getCause() : error;
        if (cause instanceof Refused refused) {
            return refused.outcome;
        }
        throw error instanceof CompletionException wrapped ? wrapped : new CompletionException(error);
    }

    /** Thrown, not returned, so the insert it follows rolls back. */
    private static final class Refused extends SQLException {
        private final transient Outcome outcome;

        Refused(Outcome outcome) {
            super("order refused: " + outcome);
            this.outcome = outcome;
        }
    }
}
