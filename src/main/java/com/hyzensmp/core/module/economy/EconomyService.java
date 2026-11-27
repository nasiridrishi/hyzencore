package com.hyzensmp.core.module.economy;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Schedulers;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * The money core. All amounts are {@link BigDecimal} at scale 2, HALF_UP.
 *
 * <p>Since migration 003 the store decides every debit, and the map here is only a read cache for
 * {@link #balance}, {@code /baltop} and Vault's synchronous {@code getBalance}. It may lag a change
 * made inside someone else's transaction, which is safe because it authorises nothing.
 */
public final class EconomyService {

    public enum Result { OK, INSUFFICIENT_FUNDS, INVALID_AMOUNT, NOT_READY, UNAVAILABLE }

    static final String NAMESPACE = "economy";
    static final String KEY = "balance";
    public static final int SCALE = 2;

    private final HyzenCore plugin;
    private final BalanceStore store;
    private final Map<UUID, BigDecimal> cache = new ConcurrentHashMap<>();
    private final List<Consumer<UUID>> listeners = new CopyOnWriteArrayList<>();

    private volatile boolean loaded;

    private final BigDecimal startingBalance;
    private final String symbol;
    private final String singular;
    private final String plural;

    public EconomyService(HyzenCore plugin) {
        this.plugin = plugin;
        this.startingBalance = normalize(BigDecimal.valueOf(
                plugin.getConfig().getDouble("modules.economy.starting-balance", 0)));
        this.symbol = plugin.getConfig().getString("modules.economy.currency-symbol", "$");
        this.singular = plugin.getConfig().getString("modules.economy.currency-name-singular", "coin");
        this.plural = plugin.getConfig().getString("modules.economy.currency-name-plural", "coins");
        this.store = plugin.database() == null
                ? new DocumentBalanceStore(plugin, startingBalance)
                : new SqlBalanceStore(plugin, plugin.database(), startingBalance);
        loadAll();
    }

    private void loadAll() {
        Schedulers.async(plugin, () -> {
            try {
                cache.putAll(store.loadAll());
            } catch (Exception failed) {
                plugin.getLogger().severe("Could not load balances: " + failed.getMessage());
            } finally {
                loaded = true;
                plugin.getLogger().info("Economy ready: " + cache.size() + " balance(s) loaded.");
            }
        });
    }

    /** Whether every stored balance is resident. Displays are unreliable until this is true. */
    public boolean ready() {
        return loaded;
    }

    /** Whether money can move inside a caller's transaction. False on the file backend. */
    public boolean transactional() {
        return store.transactional();
    }

    // --- reads (cache) ---

    public BigDecimal balance(UUID uuid) {
        return cache.getOrDefault(uuid, startingBalance);
    }

    /** The cached balance, or null when nothing is recorded for {@code uuid}. */
    public BigDecimal recorded(UUID uuid) {
        return cache.get(uuid);
    }

    public boolean has(UUID uuid, BigDecimal amount) {
        return balance(uuid).compareTo(amount) >= 0;
    }

    /** Snapshot of the top {@code n} recorded balances, highest first. */
    public List<Map.Entry<UUID, BigDecimal>> top(int n) {
        List<Map.Entry<UUID, BigDecimal>> all = new ArrayList<>(cache.entrySet());
        all.sort(Map.Entry.<UUID, BigDecimal>comparingByValue().reversed());
        return all.subList(0, Math.min(n, all.size()));
    }

    // --- mutations ---

    /**
     * Mutations wait for the load: on the document store it decides the balance, and on the SQL store
     * it also runs the one-shot import, which a seeded row would cause to be skipped entirely.
     */
    public Result deposit(UUID uuid, BigDecimal amount) {
        if (!loaded) {
            return Result.NOT_READY;
        }
        if (invalidPositive(amount)) {
            return Result.INVALID_AMOUNT;
        }
        return change(uuid, amount, true);
    }

    public Result withdraw(UUID uuid, BigDecimal amount) {
        if (!loaded) {
            return Result.NOT_READY;
        }
        if (invalidPositive(amount)) {
            return Result.INVALID_AMOUNT;
        }
        return change(uuid, amount.negate(), false);
    }

    /** Set an absolute balance (admin). Rejects negative or >2-decimal amounts. */
    public Result setBalance(UUID uuid, BigDecimal amount) {
        if (!loaded) {
            return Result.NOT_READY;
        }
        if (amount == null || amount.signum() < 0 || amount.scale() > SCALE) {
            return Result.INVALID_AMOUNT;
        }
        try {
            cache.put(uuid, store.set(uuid, amount));
            changed(uuid);
            return Result.OK;
        } catch (Exception failed) {
            return unavailable("set balance for " + uuid, failed);
        }
    }

    public Result transfer(UUID from, UUID to, BigDecimal amount) {
        if (!loaded) {
            return Result.NOT_READY;
        }
        if (invalidPositive(amount)) {
            return Result.INVALID_AMOUNT;
        }
        try {
            Map<UUID, BigDecimal> moved = store.transfer(from, to, amount);
            if (moved == null) {
                return Result.INSUFFICIENT_FUNDS;
            }
            cache.putAll(moved);
            moved.keySet().forEach(this::changed);
            return Result.OK;
        } catch (Exception failed) {
            return unavailable("transfer from " + from, failed);
        }
    }

    private Result change(UUID uuid, BigDecimal delta, boolean allowNegativeResult) {
        try {
            BigDecimal balance = store.apply(uuid, delta, allowNegativeResult);
            if (balance == null) {
                return Result.INSUFFICIENT_FUNDS;
            }
            cache.put(uuid, balance);
            changed(uuid);
            return Result.OK;
        } catch (Exception failed) {
            return unavailable("change balance for " + uuid, failed);
        }
    }

    /** A refusal, not the silent success an unreachable database used to produce. */
    private Result unavailable(String what, Exception failed) {
        plugin.getLogger().severe("Economy could not " + what + ": " + failed.getMessage());
        return Result.UNAVAILABLE;
    }

    // --- mutations inside a caller's transaction ---

    /**
     * Debit as part of work the caller is already committing. The cache is left alone until the
     * transaction commits; call {@link #refresh} then.
     */
    public Result debit(Connection connection, UUID uuid, BigDecimal amount) throws SQLException {
        if (!loaded) {
            return Result.NOT_READY;
        }
        if (invalidPositive(amount)) {
            return Result.INVALID_AMOUNT;
        }
        return store.debitIn(connection, uuid, amount);
    }

    /** Credit as part of the caller's transaction. See {@link #debit}. */
    public Result credit(Connection connection, UUID uuid, BigDecimal amount) throws SQLException {
        if (!loaded) {
            return Result.NOT_READY;
        }
        if (invalidPositive(amount)) {
            return Result.INVALID_AMOUNT;
        }
        return store.creditIn(connection, uuid, amount);
    }

    /** Re-read balances a committed transaction changed, so displays catch up. Never blocks a caller. */
    public void refresh(UUID... players) {
        Schedulers.async(plugin, () -> {
            for (UUID player : players) {
                try {
                    BigDecimal current = store.read(player);
                    if (current != null) {
                        cache.put(player, current);
                        changed(player);
                    }
                } catch (Exception failed) {
                    plugin.getLogger().warning("Could not refresh the cached balance for " + player
                            + ": " + failed.getMessage());
                }
            }
        });
    }

    /** Drops cached balances. refresh() cannot do this: it never writes when the row is gone. */
    public void forget(UUID... players) {
        for (UUID player : players) {
            cache.remove(player);
            changed(player);
        }
    }

    /** Hears every cached balance change, on whichever thread made it, so keep it cheap. Returns the unsubscribe. */
    public Runnable onChange(Consumer<UUID> listener) {
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    private void changed(UUID uuid) {
        for (Consumer<UUID> listener : listeners) {
            try {
                listener.accept(uuid);
            } catch (RuntimeException failed) {
                plugin.getLogger().warning("A balance listener failed: " + failed.getMessage());
            }
        }
    }

    private static boolean invalidPositive(BigDecimal amount) {
        return amount == null || amount.signum() <= 0 || amount.scale() > SCALE;
    }

    static BigDecimal normalize(BigDecimal amount) {
        return amount.setScale(SCALE, RoundingMode.HALF_UP);
    }

    // --- currency presentation ---

    public BigDecimal startingBalance() {
        return startingBalance;
    }

    public String symbol() {
        return symbol;
    }

    public String currencyName(BigDecimal amount) {
        return amount.compareTo(BigDecimal.ONE) == 0 ? singular : plural;
    }

    /** e.g. {@code $1,000.50}. Display only: nothing may parse this back. */
    public String format(BigDecimal amount) {
        return symbol + String.format(Locale.US, "%,.2f", normalize(amount));
    }
}
