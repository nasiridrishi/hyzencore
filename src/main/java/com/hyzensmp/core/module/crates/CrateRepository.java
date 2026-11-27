package com.hyzensmp.core.module.crates;

import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.storage.Database;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Every crate query. Money moves only inside the transaction that changes the keys it pays for. */
final class CrateRepository {

    enum Outcome { OK, NO_KEYS, COMPLETE, INSUFFICIENT_FUNDS, NOT_READY, DUPLICATE_REF }

    record Keys(int paid, int free) {

        int total() {
            return paid + free;
        }
    }

    record State(Keys keys, Set<String> owned) { }

    record Bought(Outcome outcome, Keys keys) { }

    record Returned(int keys, BigDecimal amount) {

        static final Returned NONE = new Returned(0, BigDecimal.ZERO);
    }

    record Opened(Outcome outcome, boolean duplicate, BigDecimal refund, Keys keys, Returned returned) {

        static Opened refused(Outcome outcome) {
            return new Opened(outcome, false, BigDecimal.ZERO, null, Returned.NONE);
        }
    }

    private final Database database;

    CrateRepository(Database database) {
        this.database = database;
    }

    CompletableFuture<State> state(UUID player) {
        return database.read(connection -> new State(keysIn(connection, player), owned(connection, player)));
    }

    CompletableFuture<Set<String>> owned(UUID player) {
        return database.read(connection -> owned(connection, player));
    }

    /** Debit first: a failed debit returns before any write, and the early return commits nothing. */
    CompletableFuture<Bought> buy(UUID player, int count, BigDecimal price, List<String> catalogue, EconomyService economy) {
        return database.transaction(connection -> {
            if (complete(connection, player, catalogue)) {
                return new Bought(Outcome.COMPLETE, null);
            }
            BigDecimal cost = price.multiply(BigDecimal.valueOf(count)).setScale(EconomyService.SCALE, RoundingMode.UNNECESSARY);
            EconomyService.Result paid = economy.debit(connection, player, cost);
            switch (paid) {
                case OK -> { }
                case INSUFFICIENT_FUNDS -> {
                    return new Bought(Outcome.INSUFFICIENT_FUNDS, null);
                }
                case NOT_READY -> {
                    return new Bought(Outcome.NOT_READY, null);
                }
                default -> throw new SQLException("could not take " + cost + " from " + player + " for crate keys: " + paid);
            }
            try (PreparedStatement upsert = connection.prepareStatement(
                    "INSERT INTO hyzen_crate_keys (uuid, paid_keys, paid_total) VALUES (?, ?, ?) ON CONFLICT (uuid) DO UPDATE "
                            + "SET paid_keys = hyzen_crate_keys.paid_keys + EXCLUDED.paid_keys, "
                            + "paid_total = hyzen_crate_keys.paid_total + EXCLUDED.paid_total")) {
                upsert.setObject(1, player);
                upsert.setInt(2, count);
                upsert.setBigDecimal(3, cost);
                upsert.executeUpdate();
            }
            log(connection, player, "BUY", count, true, cost, null, false, null, null);
            return new Bought(Outcome.OK, keysIn(connection, player));
        });
    }

    /** Free keys never refund, so a vote or store key cannot be turned into money. */
    CompletableFuture<Outcome> give(UUID player, int count, String actor, String ref) {
        return database.transaction(connection -> {
            if (!log(connection, player, "GIVE", count, false, BigDecimal.ZERO, null, false, actor, ref)) {
                return Outcome.DUPLICATE_REF;
            }
            try (PreparedStatement upsert = connection.prepareStatement(
                    "INSERT INTO hyzen_crate_keys (uuid, free_keys) VALUES (?, ?) ON CONFLICT (uuid) DO UPDATE "
                            + "SET free_keys = hyzen_crate_keys.free_keys + EXCLUDED.free_keys")) {
                upsert.setObject(1, player);
                upsert.setInt(2, count);
                upsert.executeUpdate();
            }
            return Outcome.OK;
        });
    }

    /** Spends a paid key before a free one; a paid duplicate refunds a share of what that key cost, not today's price. */
    CompletableFuture<Opened> open(UUID player, String cosmetic, int refundPercent, List<String> catalogue, EconomyService economy) {
        return database.transaction(connection -> {
            int paid;
            int free;
            BigDecimal paidTotal;
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT paid_keys, free_keys, paid_total FROM hyzen_crate_keys WHERE uuid = ? FOR UPDATE")) {
                select.setObject(1, player);
                try (ResultSet rows = select.executeQuery()) {
                    if (!rows.next()) {
                        return Opened.refused(Outcome.NO_KEYS);
                    }
                    paid = rows.getInt(1);
                    free = rows.getInt(2);
                    paidTotal = rows.getBigDecimal(3);
                }
            }
            if (paid + free == 0) {
                return Opened.refused(Outcome.NO_KEYS);
            }
            if (complete(connection, player, catalogue)) {
                Returned returned = returnPaid(connection, player, paid, paidTotal, economy);
                return new Opened(Outcome.COMPLETE, false, BigDecimal.ZERO, keysIn(connection, player), returned);
            }
            boolean usePaid = paid > 0;
            BigDecimal share = usePaid
                    ? paidTotal.divide(BigDecimal.valueOf(paid), EconomyService.SCALE, RoundingMode.DOWN) : BigDecimal.ZERO;
            try (PreparedStatement spend = connection.prepareStatement(usePaid
                    ? "UPDATE hyzen_crate_keys SET paid_keys = paid_keys - 1, paid_total = paid_total - ? WHERE uuid = ?"
                    : "UPDATE hyzen_crate_keys SET free_keys = free_keys - 1 WHERE uuid = ?")) {
                if (usePaid) {
                    spend.setBigDecimal(1, share);
                    spend.setObject(2, player);
                } else {
                    spend.setObject(1, player);
                }
                spend.executeUpdate();
            }
            boolean duplicate;
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO hyzen_cosmetics (uuid, cosmetic) VALUES (?, ?) ON CONFLICT DO NOTHING")) {
                insert.setObject(1, player);
                insert.setString(2, cosmetic);
                duplicate = insert.executeUpdate() == 0;
            }
            BigDecimal refund = duplicate
                    ? share.multiply(BigDecimal.valueOf(Math.max(0, Math.min(100, refundPercent))))
                            .divide(BigDecimal.valueOf(100), EconomyService.SCALE, RoundingMode.DOWN)
                    : BigDecimal.ZERO;
            if (refund.signum() > 0 && economy.credit(connection, player, refund) != EconomyService.Result.OK) {
                throw new SQLException("could not refund " + refund + " to " + player + " for a duplicate cosmetic");
            }
            log(connection, player, "OPEN", 1, usePaid, refund, cosmetic, duplicate, null, null);
            Returned returned = !duplicate && complete(connection, player, catalogue)
                    ? returnPaid(connection, player, usePaid ? paid - 1 : paid, usePaid ? paidTotal.subtract(share) : paidTotal, economy)
                    : Returned.NONE;
            return new Opened(Outcome.OK, duplicate, refund, keysIn(connection, player), returned);
        });
    }

    /** A full collection leaves bought keys with nothing to give, so what they cost goes back; free keys wait for new cosmetics. */
    private static Returned returnPaid(Connection connection, UUID player, int keys, BigDecimal total, EconomyService economy)
            throws SQLException {
        if (keys <= 0) {
            return Returned.NONE;
        }
        try (PreparedStatement clear = connection.prepareStatement(
                "UPDATE hyzen_crate_keys SET paid_keys = 0, paid_total = 0 WHERE uuid = ?")) {
            clear.setObject(1, player);
            clear.executeUpdate();
        }
        if (total.signum() > 0 && economy.credit(connection, player, total) != EconomyService.Result.OK) {
            throw new SQLException("could not return " + total + " to " + player + " for unopened crate keys");
        }
        log(connection, player, "REFUND", keys, true, total, null, false, null, null);
        return new Returned(keys, total);
    }

    private static boolean complete(Connection connection, UUID player, List<String> catalogue) throws SQLException {
        if (catalogue.isEmpty()) {
            return true;
        }
        try (PreparedStatement count = connection.prepareStatement(
                "SELECT COUNT(*) FROM hyzen_cosmetics WHERE uuid = ? AND cosmetic = ANY (?)")) {
            Array ids = connection.createArrayOf("text", catalogue.toArray());
            count.setObject(1, player);
            count.setArray(2, ids);
            try (ResultSet rows = count.executeQuery()) {
                rows.next();
                return rows.getInt(1) >= catalogue.size();
            }
        }
    }

    private static Keys keysIn(Connection connection, UUID player) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT paid_keys, free_keys FROM hyzen_crate_keys WHERE uuid = ?")) {
            select.setObject(1, player);
            try (ResultSet rows = select.executeQuery()) {
                return rows.next() ? new Keys(rows.getInt(1), rows.getInt(2)) : new Keys(0, 0);
            }
        }
    }

    private static Set<String> owned(Connection connection, UUID player) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("SELECT cosmetic FROM hyzen_cosmetics WHERE uuid = ?")) {
            select.setObject(1, player);
            Set<String> out = new HashSet<>();
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    out.add(rows.getString(1));
                }
            }
            return out;
        }
    }

    /** False when {@code ref} was used before, in which case nothing was written. */
    private static boolean log(Connection connection, UUID player, String action, int keys, boolean paid, BigDecimal amount,
                               String cosmetic, boolean duplicate, String actor, String ref) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO hyzen_crate_log (uuid, action, keys, paid, amount, cosmetic, duplicate, actor, ref) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (ref) DO NOTHING")) {
            insert.setObject(1, player);
            insert.setString(2, action);
            insert.setInt(3, keys);
            insert.setBoolean(4, paid);
            insert.setBigDecimal(5, amount);
            insert.setString(6, cosmetic);
            insert.setBoolean(7, duplicate);
            insert.setString(8, actor);
            insert.setString(9, ref);
            return insert.executeUpdate() == 1;
        }
    }
}
