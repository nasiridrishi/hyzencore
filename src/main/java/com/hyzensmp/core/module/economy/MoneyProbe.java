package com.hyzensmp.core.module.economy;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.economy.EconomyService.Result;
import com.hyzensmp.core.storage.Database;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** TEMPORARY. Migration 003 checks, run from the console. Delete with {@code com.hyzensmp.core.dev}. */
public final class MoneyProbe {

    private static final UUID A = UUID.fromString("00000000-0000-4000-8000-00000000d003");
    private static final UUID B = UUID.fromString("00000000-0000-4000-8000-00000000d004");
    private static final UUID FRESH = UUID.fromString("00000000-0000-4000-8000-00000000d005");

    private MoneyProbe() {
    }

    public static void run(HyzenCore plugin, EconomyService economy, Consumer<String> log) {
        log.accept("== 003 money checks ==");
        int bad = 0;
        try {
            if (reset(plugin.database(), economy, log) < 0) {
                bad++;
            }
            bad += basics(economy, log);
            if (!economy.transactional() || plugin.database() == null) {
                log.accept("   note   document store: the SQL-only checks do not apply");
                log.accept(bad == 0 ? "ALL PASS" : bad + " FAILURE(S)");
                return;
            }
            bad += cacheIsNotAuthority(plugin.database(), economy, log);
            bad += concurrency(plugin.database(), economy, log);
            bad += rollback(plugin.database(), economy, log);
        } catch (Throwable failed) {
            log.accept("   FAIL   threw: " + failed);
            bad++;
        }
        log.accept(bad == 0 ? "ALL PASS" : bad + " FAILURE(S)");
        log.accept("   note   rows left under " + A + ", " + B + ", " + FRESH
                + "; the next run and /dbtest cleanup clear them.");
    }

    /** Deleting the row is not enough: balance() reads the cache, which must be evicted with it. */
    public static int reset(Database database, EconomyService economy, Consumer<String> log) {
        if (database == null) {
            return 0;
        }
        try {
            int removed = database.blocking(connection -> {
                try (PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM hyzen_balances WHERE uuid IN (?, ?, ?)")) {
                    int index = 1;
                    for (UUID probe : touched()) {
                        delete.setObject(index++, probe);
                    }
                    return delete.executeUpdate();
                }
            });
            if (economy != null) {
                economy.forget(A, B, FRESH);
            }
            log.accept("   reset  " + removed + " balance row(s) from earlier runs");
            return removed;
        } catch (Exception failed) {
            log.accept("   FAIL   the fixture reset threw: " + failed);
            return -1;
        }
    }

    private static int basics(EconomyService economy, Consumer<String> log) {
        log.accept("-- deposit, withdraw, transfer --");
        int bad = 0;
        bad += is(log, "set A to 1000", economy.setBalance(A, new BigDecimal("1000.00")), Result.OK);
        bad += is(log, "set B to 0", economy.setBalance(B, BigDecimal.ZERO), Result.OK);
        bad += is(log, "withdraw 250 from A", economy.withdraw(A, new BigDecimal("250.00")), Result.OK);
        bad += eq(log, "A now 750", economy.balance(A), "750.00");
        bad += is(log, "overdraw A refused", economy.withdraw(A, new BigDecimal("100000.00")),
                Result.INSUFFICIENT_FUNDS);
        bad += eq(log, "A untouched after refusal", economy.balance(A), "750.00");
        bad += is(log, "transfer 250 A to B", economy.transfer(A, B, new BigDecimal("250.00")), Result.OK);
        bad += eq(log, "A now 500", economy.balance(A), "500.00");
        bad += eq(log, "B now 250", economy.balance(B), "250.00");
        bad += is(log, "transfer beyond A refused", economy.transfer(A, B, new BigDecimal("99999.00")),
                Result.INSUFFICIENT_FUNDS);
        bad += eq(log, "B unchanged after refused transfer", economy.balance(B), "250.00");

        // A player with no row still owns the starting balance, so a debit has to seed one first.
        bad += is(log, "fresh player debits from the starting balance",
                economy.withdraw(FRESH, new BigDecimal("1.00")), Result.OK);
        bad += eq(log, "fresh player now starting minus 1", economy.balance(FRESH),
                economy.startingBalance().subtract(BigDecimal.ONE).toPlainString());
        return bad;
    }

    /** The point of 003: a cached figure must never be able to authorise a spend. */
    private static int cacheIsNotAuthority(Database database, EconomyService economy, Consumer<String> log) {
        log.accept("-- the row decides, not the cache --");
        int bad = 0;
        try {
            database.blocking(connection -> {
                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE hyzen_balances SET amount = 10.00 WHERE uuid = ?")) {
                    update.setObject(1, A);
                    update.executeUpdate();
                }
                return null;
            });
            bad += eq(log, "cache still reads the stale 500", economy.balance(A), "500.00");
            bad += is(log, "withdrawing 400 is refused anyway",
                    economy.withdraw(A, new BigDecimal("400.00")), Result.INSUFFICIENT_FUNDS);
            bad += is(log, "withdrawing 5 succeeds", economy.withdraw(A, new BigDecimal("5.00")), Result.OK);
            bad += eq(log, "cache caught up to 5", economy.balance(A), "5.00");
        } catch (Exception failed) {
            log.accept("   FAIL   " + failed);
            bad++;
        }
        return bad;
    }

    /** What a JVM lock got right by accident and the SQL predicate has to get right on purpose. */
    private static int concurrency(Database database, EconomyService economy, Consumer<String> log) {
        log.accept("-- 16 threads racing a balance that affords 10 --");
        economy.setBalance(A, new BigDecimal("100.00"));
        AtomicInteger wins = new AtomicInteger();
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(16);
        for (int i = 0; i < 16; i++) {
            Thread worker = new Thread(() -> {
                try {
                    go.await();
                    if (economy.withdraw(A, new BigDecimal("10.00")) == Result.OK) {
                        wins.incrementAndGet();
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }, "money-probe-" + i);
            worker.setDaemon(true);
            worker.start();
        }
        go.countDown();
        try {
            done.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        int bad = assertTrue(log, "exactly 10 of 16 succeeded (got " + wins.get() + ")", wins.get() == 10);
        bad += eq(log, "balance landed on zero, never negative", read(database, A), "0.00");
        return bad;
    }

    private static int rollback(Database database, EconomyService economy, Consumer<String> log) {
        log.accept("-- transactional debit --");
        economy.setBalance(A, new BigDecimal("100.00"));
        int bad = 0;

        try {
            database.transaction(connection -> {
                economy.debit(connection, A, new BigDecimal("40.00"));
                throw new IllegalStateException("deliberate");
            }).join();
            bad += assertTrue(log, "a throwing transaction propagates", false);
        } catch (Exception expected) {
            bad += assertTrue(log, "a throwing transaction propagates", true);
        }
        bad += eq(log, "debit rolled back with it", read(database, A), "100.00");

        Result refused = database.transaction(connection ->
                economy.debit(connection, A, new BigDecimal("99999.00"))).join();
        bad += is(log, "over-debit inside a transaction is refused", refused, Result.INSUFFICIENT_FUNDS);
        bad += eq(log, "balance untouched", read(database, A), "100.00");

        Result ok = database.transaction(connection ->
                economy.debit(connection, A, new BigDecimal("30.00"))).join();
        bad += is(log, "committed debit succeeds", ok, Result.OK);
        bad += eq(log, "row shows 70", read(database, A), "70.00");

        economy.refresh(A);
        try {
            Thread.sleep(300);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        bad += eq(log, "refresh caught the cache up", economy.balance(A), "70.00");
        return bad;
    }

    // --- helpers ---

    private static String read(Database database, UUID uuid) {
        try {
            return database.blocking(connection -> {
                try (PreparedStatement select = connection.prepareStatement(
                        "SELECT amount FROM hyzen_balances WHERE uuid = ?")) {
                    select.setObject(1, uuid);
                    try (ResultSet rows = select.executeQuery()) {
                        return rows.next() ? rows.getBigDecimal(1).toPlainString() : "(no row)";
                    }
                }
            });
        } catch (Exception failed) {
            return "(error " + failed.getMessage() + ")";
        }
    }

    private static int is(Consumer<String> log, String label, Result actual, Result expected) {
        return assertTrue(log, label + " -> " + actual, actual == expected);
    }

    private static int eq(Consumer<String> log, String label, Object actual, String expected) {
        String got = String.valueOf(actual);
        return assertTrue(log, label + " -> " + got, expected.equals(got));
    }

    private static int assertTrue(Consumer<String> log, String label, boolean condition) {
        log.accept(String.format("   %-6s %s", condition ? "ok" : "FAIL", label));
        return condition ? 0 : 1;
    }

    /** Uuids this probe writes to, so the caller can clean up afterwards. */
    public static List<UUID> touched() {
        return List.of(A, B, FRESH);
    }
}
