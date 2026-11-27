package com.hyzensmp.core.module.economy;

import com.hyzensmp.core.module.economy.EconomyService.Result;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

/**
 * Where balances live. Two implementations, because {@code storage.type: file} is still the fallback
 * when the database cannot be opened.
 */
interface BalanceStore {

    /** Blocking; called off the main thread at enable. */
    Map<UUID, BigDecimal> loadAll() throws Exception;

    /** Apply a signed change and return the new balance, or null if it was refused. */
    BigDecimal apply(UUID uuid, BigDecimal delta, boolean allowNegativeResult) throws Exception;

    BigDecimal set(UUID uuid, BigDecimal amount) throws Exception;

    /** The moved balances, or null if {@code from} could not cover it. */
    Map<UUID, BigDecimal> transfer(UUID from, UUID to, BigDecimal amount) throws Exception;

    /** Debit inside a caller's transaction. Refused on a store that cannot join one. */
    default Result debitIn(Connection connection, UUID uuid, BigDecimal amount) throws SQLException {
        return Result.UNAVAILABLE;
    }

    default Result creditIn(Connection connection, UUID uuid, BigDecimal amount) throws SQLException {
        return Result.UNAVAILABLE;
    }

    /** Stored balance, bypassing any cache, to reconcile after a transaction commits. */
    default BigDecimal read(UUID uuid) throws Exception {
        return null;
    }

    default boolean transactional() {
        return false;
    }
}
