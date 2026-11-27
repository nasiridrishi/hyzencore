package com.hyzensmp.core.module.economy;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.economy.EconomyService.Result;
import com.hyzensmp.core.storage.Database;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Balances in {@code hyzen_balances}. Every debit is authorised by the SQL predicate rather than by
 * a cached figure, which is what lets {@link EconomyService} serve reads from a cache that may lag.
 *
 * <p>Mutations block the calling thread, because Vault's economy API is synchronous.
 */
final class SqlBalanceStore implements BalanceStore {

    /** A tick is 50 ms, so a wedged database must fail fast rather than hang a region thread. */
    private static final int TIMEOUT_SECONDS = 3;

    private static final String SEED =
            "INSERT INTO hyzen_balances (uuid, amount) VALUES (?, ?) ON CONFLICT (uuid) DO NOTHING";

    private final HyzenCore plugin;
    private final Database database;
    private final BigDecimal startingBalance;

    SqlBalanceStore(HyzenCore plugin, Database database, BigDecimal startingBalance) {
        this.plugin = plugin;
        this.database = database;
        this.startingBalance = startingBalance;
    }

    @Override
    public boolean transactional() {
        return true;
    }

    @Override
    public Map<UUID, BigDecimal> loadAll() throws SQLException {
        importFromDocuments();
        return database.blocking(connection -> {
            Map<UUID, BigDecimal> out = new HashMap<>();
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT uuid, amount FROM hyzen_balances");
                 ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    out.put(UUID.fromString(rows.getString("uuid")), rows.getBigDecimal("amount"));
                }
            }
            return out;
        });
    }

    @Override
    public BigDecimal apply(UUID uuid, BigDecimal delta, boolean allowNegativeResult) throws SQLException {
        return database.blocking(connection -> {
            seed(connection, uuid);
            return move(connection, uuid, delta, allowNegativeResult);
        });
    }

    @Override
    public BigDecimal set(UUID uuid, BigDecimal amount) throws SQLException {
        BigDecimal value = EconomyService.normalize(amount);
        return database.blocking(connection -> {
            try (PreparedStatement upsert = connection.prepareStatement(
                    "INSERT INTO hyzen_balances (uuid, amount) VALUES (?, ?) "
                            + "ON CONFLICT (uuid) DO UPDATE SET amount = EXCLUDED.amount, updated_at = now()")) {
                upsert.setQueryTimeout(TIMEOUT_SECONDS);
                upsert.setObject(1, uuid);
                upsert.setBigDecimal(2, value);
                upsert.executeUpdate();
            }
            return value;
        });
    }

    @Override
    public Map<UUID, BigDecimal> transfer(UUID from, UUID to, BigDecimal amount) throws SQLException {
        return database.blocking(connection -> {
            seed(connection, from);
            seed(connection, to);
            BigDecimal remaining = move(connection, from, amount.negate(), false);
            if (remaining == null) {
                return null;
            }
            Map<UUID, BigDecimal> moved = new HashMap<>();
            moved.put(from, remaining);
            moved.put(to, move(connection, to, amount, true));
            return moved;
        });
    }

    // --- transactional hooks, for the auction house ---

    @Override
    public Result debitIn(Connection connection, UUID uuid, BigDecimal amount) throws SQLException {
        seed(connection, uuid);
        return move(connection, uuid, amount.negate(), false) == null
                ? Result.INSUFFICIENT_FUNDS : Result.OK;
    }

    @Override
    public Result creditIn(Connection connection, UUID uuid, BigDecimal amount) throws SQLException {
        seed(connection, uuid);
        move(connection, uuid, amount, true);
        return Result.OK;
    }

    @Override
    public BigDecimal read(UUID uuid) throws SQLException {
        return database.blocking(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT amount FROM hyzen_balances WHERE uuid = ?")) {
                select.setQueryTimeout(TIMEOUT_SECONDS);
                select.setObject(1, uuid);
                try (ResultSet rows = select.executeQuery()) {
                    return rows.next() ? rows.getBigDecimal(1) : startingBalance;
                }
            }
        });
    }

    // --- helpers ---

    /** Starting balance is 500, not 0, so an absent row does not mean an empty pocket. */
    private void seed(Connection connection, UUID uuid) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(SEED)) {
            insert.setQueryTimeout(TIMEOUT_SECONDS);
            insert.setObject(1, uuid);
            insert.setBigDecimal(2, startingBalance);
            insert.executeUpdate();
        }
    }

    /** The guard lives in the WHERE clause so two concurrent debits cannot both succeed. */
    private BigDecimal move(Connection connection, UUID uuid, BigDecimal delta, boolean allowNegativeResult)
            throws SQLException {
        String guard = allowNegativeResult ? "" : " AND amount + ? >= 0";
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE hyzen_balances SET amount = amount + ?, updated_at = now() "
                        + "WHERE uuid = ?" + guard + " RETURNING amount")) {
            update.setQueryTimeout(TIMEOUT_SECONDS);
            update.setBigDecimal(1, delta);
            update.setObject(2, uuid);
            if (!allowNegativeResult) {
                update.setBigDecimal(3, delta);
            }
            try (ResultSet rows = update.executeQuery()) {
                return rows.next() ? rows.getBigDecimal(1) : null;
            }
        }
    }

    /**
     * Copy balances out of the document store, once. Follows the YamlImport rule: only into an empty
     * table, and the {@code economy} documents are never deleted, so they stay as the rollback.
     */
    private void importFromDocuments() throws SQLException {
        boolean empty = database.blocking(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT count(*) FROM hyzen_balances");
                 ResultSet rows = select.executeQuery()) {
                return rows.next() && rows.getInt(1) == 0;
            }
        });
        if (!empty) {
            return;
        }

        Map<UUID, BigDecimal> found = new HashMap<>();
        for (String id : plugin.storage().listIds(EconomyService.NAMESPACE)) {
            UUID uuid;
            try {
                uuid = UUID.fromString(id);
            } catch (IllegalArgumentException notAUuid) {
                continue;
            }
            try {
                String raw = plugin.storage().load(EconomyService.NAMESPACE, id).join()
                        .getString(EconomyService.KEY);
                if (raw != null) {
                    found.put(uuid, EconomyService.normalize(new BigDecimal(raw)));
                }
            } catch (Exception failed) {
                plugin.getLogger().warning("Balance import: could not read " + id + ": " + failed.getMessage());
            }
        }
        if (found.isEmpty()) {
            return;
        }

        database.blocking(connection -> {
            try (PreparedStatement insert = connection.prepareStatement(SEED)) {
                for (Map.Entry<UUID, BigDecimal> entry : found.entrySet()) {
                    insert.setObject(1, entry.getKey());
                    insert.setBigDecimal(2, entry.getValue());
                    insert.addBatch();
                }
                insert.executeBatch();
            }
            return null;
        });
        plugin.getLogger().info("Imported " + found.size() + " balance(s) into hyzen_balances. "
                + "The economy documents are left in place.");
    }
}
