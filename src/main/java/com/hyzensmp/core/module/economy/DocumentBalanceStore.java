package com.hyzensmp.core.module.economy;

import com.hyzensmp.core.HyzenCore;
import org.bukkit.configuration.file.YamlConfiguration;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The pre-003 store: one YAML document per player, memory authoritative, writes fire-and-forget.
 * It carries its own lock, since without a SQL predicate there is nothing else to serialise on.
 */
final class DocumentBalanceStore implements BalanceStore {

    private final HyzenCore plugin;
    private final BigDecimal startingBalance;
    private final Map<UUID, BigDecimal> resident = new ConcurrentHashMap<>();
    private final ReentrantLock lock = new ReentrantLock();

    DocumentBalanceStore(HyzenCore plugin, BigDecimal startingBalance) {
        this.plugin = plugin;
        this.startingBalance = startingBalance;
    }

    @Override
    public Map<UUID, BigDecimal> loadAll() {
        Map<UUID, BigDecimal> out = new HashMap<>();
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
                    out.put(uuid, EconomyService.normalize(new BigDecimal(raw)));
                }
            } catch (Exception failed) {
                plugin.getLogger().warning("Could not load balance for " + id + ": " + failed.getMessage());
            }
        }
        resident.putAll(out);
        return out;
    }

    @Override
    public BigDecimal apply(UUID uuid, BigDecimal delta, boolean allowNegativeResult) {
        lock.lock();
        try {
            BigDecimal next = EconomyService.normalize(current(uuid).add(delta));
            if (!allowNegativeResult && next.signum() < 0) {
                return null;
            }
            return write(uuid, next);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public BigDecimal set(UUID uuid, BigDecimal amount) {
        lock.lock();
        try {
            return write(uuid, EconomyService.normalize(amount));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Map<UUID, BigDecimal> transfer(UUID from, UUID to, BigDecimal amount) {
        lock.lock();
        try {
            BigDecimal remaining = EconomyService.normalize(current(from).subtract(amount));
            if (remaining.signum() < 0) {
                return null;
            }
            Map<UUID, BigDecimal> moved = new HashMap<>();
            moved.put(from, write(from, remaining));
            moved.put(to, write(to, EconomyService.normalize(current(to).add(amount))));
            return moved;
        } finally {
            lock.unlock();
        }
    }

    private BigDecimal current(UUID uuid) {
        return resident.getOrDefault(uuid, startingBalance);
    }

    /** Caller holds the lock. The save is fire-and-forget, which is exactly why 003 exists. */
    private BigDecimal write(UUID uuid, BigDecimal value) {
        resident.put(uuid, value);
        YamlConfiguration document = new YamlConfiguration();
        document.set(EconomyService.KEY, value.toPlainString());
        plugin.storage().save(EconomyService.NAMESPACE, uuid.toString(), document)
                .exceptionally(error -> {
                    plugin.getLogger().warning("Could not save balance for " + uuid + ": " + error.getMessage());
                    return null;
                });
        return value;
    }
}
