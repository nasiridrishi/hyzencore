package com.hyzensmp.core.module.coins;

import com.hyzensmp.core.module.coins.CoinSettings.ShopEntry;
import com.hyzensmp.core.storage.Database;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Every balance change locks the player's row, moves it and writes its log line in one transaction. */
final class CoinStore {

    enum Action { GIVE, TAKE, SET }

    enum Outcome { OK, INSUFFICIENT, LIMIT, SOLD_OUT }

    record Result(Outcome outcome, long balance, long delta) { }

    /** A tick is 50 ms, and purchases and admin changes run on one; a wedged database must fail fast. */
    private static final int TIMEOUT_SECONDS = 3;

    private final Database database;

    CoinStore(Database database) {
        this.database = database;
    }

    Map<UUID, Long> loadAll() throws SQLException {
        return database.blocking(connection -> {
            Map<UUID, Long> out = new HashMap<>();
            try (PreparedStatement select = prepare(connection, "SELECT uuid, amount FROM hyzen_coins");
                 ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    out.put(UUID.fromString(rows.getString(1)), rows.getLong(2));
                }
            }
            return out;
        });
    }

    CompletableFuture<Double> progress(UUID player) {
        return database.read(connection -> {
            try (PreparedStatement select = prepare(connection, "SELECT progress FROM hyzen_coin_progress WHERE uuid = ?")) {
                select.setObject(1, player);
                try (ResultSet rows = select.executeQuery()) {
                    return rows.next() ? rows.getDouble(1) : 0.0;
                }
            }
        });
    }

    /** Pays earned coins and stores what is left of the next one, together. */
    CompletableFuture<Long> earn(UUID player, long coins, String tier, double progress) {
        return database.transaction(connection -> {
            long balance = lock(connection, player) + coins;
            update(connection, player, balance);
            log(connection, player, coins, balance, "EARN", tier, null, null, null);
            saveProgress(connection, Map.of(player, progress));
            return balance;
        });
    }

    CompletableFuture<Void> saveProgress(Map<UUID, Double> progress) {
        return database.transaction(connection -> {
            saveProgress(connection, progress);
            return null;
        });
    }

    void saveProgressNow(Map<UUID, Double> progress) throws SQLException {
        database.blocking(connection -> {
            saveProgress(connection, progress);
            return null;
        });
    }

    Result change(UUID player, Action action, long amount, String actor) throws SQLException {
        return database.blocking(connection -> {
            long before = lock(connection, player);
            long after = switch (action) {
                case GIVE -> before + amount;
                case TAKE -> before - amount;
                case SET -> amount;
            };
            if (after < 0) {
                return new Result(Outcome.INSUFFICIENT, before, 0);
            }
            update(connection, player, after);
            log(connection, player, after - before, after, action.name(), "", null, null, actor);
            return new Result(Outcome.OK, after, after - before);
        });
    }

    /** Coins leave and the purchase is logged together; the caller hands the item over on the same tick. */
    Result buy(UUID player, ShopEntry entry) throws SQLException {
        return database.blocking(connection -> {
            long before = lock(connection, player);
            if (before < entry.price()) {
                return new Result(Outcome.INSUFFICIENT, before, 0);
            }
            if (entry.limit() > 0 && bought(connection, entry, player) >= entry.limit()) {
                return new Result(Outcome.LIMIT, before, 0);
            }
            if (entry.stock() > 0) {
                try (PreparedStatement guard = prepare(connection, "SELECT pg_advisory_xact_lock(hashtext(?))")) {
                    guard.setString(1, "hyzen_coin_stock:" + entry.key());
                    guard.execute();
                }
                if (bought(connection, entry, null) >= entry.stock()) {
                    return new Result(Outcome.SOLD_OUT, before, 0);
                }
            }
            long after = before - entry.price();
            update(connection, player, after);
            log(connection, player, -entry.price(), after, "BUY", entry.material().name(), entry.key(), entry.amount(), null);
            return new Result(Outcome.OK, after, -entry.price());
        });
    }

    /** Purchases of one entry in its window, by one player or (null) by everyone. */
    CompletableFuture<Long> boughtAsync(ShopEntry entry, UUID player) {
        return database.read(connection -> bought(connection, entry, player));
    }

    private static long bought(Connection connection, ShopEntry entry, UUID player) throws SQLException {
        String sql = "SELECT count(*) FROM hyzen_coin_log WHERE reason = 'BUY' AND item = ?"
                + (player == null ? "" : " AND uuid = ?")
                + (entry.windowHours() > 0 ? " AND at > now() - make_interval(hours => ?)" : "");
        try (PreparedStatement select = prepare(connection, sql)) {
            int i = 1;
            select.setString(i++, entry.key());
            if (player != null) {
                select.setObject(i++, player);
            }
            if (entry.windowHours() > 0) {
                select.setInt(i, entry.windowHours());
            }
            try (ResultSet rows = select.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    private static long lock(Connection connection, UUID player) throws SQLException {
        try (PreparedStatement seed = prepare(connection,
                "INSERT INTO hyzen_coins (uuid, amount) VALUES (?, 0) ON CONFLICT (uuid) DO NOTHING")) {
            seed.setObject(1, player);
            seed.executeUpdate();
        }
        try (PreparedStatement select = prepare(connection, "SELECT amount FROM hyzen_coins WHERE uuid = ? FOR UPDATE")) {
            select.setObject(1, player);
            try (ResultSet rows = select.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    private static void update(Connection connection, UUID player, long balance) throws SQLException {
        try (PreparedStatement update = prepare(connection,
                "UPDATE hyzen_coins SET amount = ?, updated_at = now() WHERE uuid = ?")) {
            update.setLong(1, balance);
            update.setObject(2, player);
            update.executeUpdate();
        }
    }

    private static void log(Connection connection, UUID player, long delta, long balance, String reason, String detail,
                            String item, Integer quantity, String actor) throws SQLException {
        try (PreparedStatement insert = prepare(connection,
                "INSERT INTO hyzen_coin_log (uuid, delta, balance, reason, detail, item, quantity, actor) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            insert.setObject(1, player);
            insert.setLong(2, delta);
            insert.setLong(3, balance);
            insert.setString(4, reason);
            insert.setString(5, detail);
            insert.setString(6, item);
            insert.setObject(7, quantity);
            insert.setString(8, actor);
            insert.executeUpdate();
        }
    }

    private static void saveProgress(Connection connection, Map<UUID, Double> progress) throws SQLException {
        try (PreparedStatement upsert = prepare(connection,
                "INSERT INTO hyzen_coin_progress (uuid, progress) VALUES (?, ?) "
                        + "ON CONFLICT (uuid) DO UPDATE SET progress = EXCLUDED.progress, updated_at = now()")) {
            for (Map.Entry<UUID, Double> entry : progress.entrySet()) {
                upsert.setObject(1, entry.getKey());
                upsert.setDouble(2, Math.max(0, entry.getValue()));
                upsert.addBatch();
            }
            upsert.executeBatch();
        }
    }

    private static PreparedStatement prepare(Connection connection, String sql) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        statement.setQueryTimeout(TIMEOUT_SECONDS);
        return statement;
    }
}
