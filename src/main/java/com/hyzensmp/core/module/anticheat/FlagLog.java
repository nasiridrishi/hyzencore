package com.hyzensmp.core.module.anticheat;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Schedulers;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** Flags in memory for {@code /sus}; repeats of a check between flushes coalesce into one row. */
final class FlagLog {

    static final int RECENT = 18;
    private static final int MAX_VERBOSE = 200;
    private static final int MAX_RETRY = 5000;
    private static final long RESYNC_HOURS = 6;

    /** One coalesced row. Mutable only while it sits in {@link #pending}, always under the monitor. */
    private static final class Entry {
        final UUID uuid;
        final String name;
        final String source;
        final String check;
        final Instant firstAt;
        int flags;
        double vl;
        String verbose = "";
        Instant lastAt;

        Entry(UUID uuid, String name, String source, String check, Instant firstAt) {
            this.uuid = uuid;
            this.name = name;
            this.source = source;
            this.check = check;
            this.firstAt = firstAt;
            this.lastAt = firstAt;
        }

        static Entry of(FlagRepository.Row row) {
            Entry entry = new Entry(row.uuid(), row.name(), row.source(), row.check(), row.firstAt());
            entry.flags = row.flags();
            entry.vl = row.vl();
            entry.verbose = row.verbose();
            entry.lastAt = row.lastAt();
            return entry;
        }

        FlagRepository.Row row() {
            return new FlagRepository.Row(uuid, name, source, check, flags, vl, verbose, firstAt, lastAt);
        }

        Flag view() {
            return new Flag(source, check, flags, vl, verbose, firstAt, lastAt);
        }
    }

    private static final class Record {
        String name;
        long total;
        Instant lastAt = Instant.EPOCH;
        final Map<String, Long> checks = new HashMap<>();
        final Deque<Entry> recent = new ArrayDeque<>();

        void add(String name, String check, long flags, Instant at) {
            if (this.name == null || !at.isBefore(lastAt)) {
                this.name = name;
            }
            total += flags;
            checks.merge(check, flags, Long::sum);
            if (at.isAfter(lastAt)) {
                lastAt = at;
            }
        }

        void pushRecent(Entry entry) {
            recent.addFirst(entry);
            while (recent.size() > RECENT) {
                recent.removeLast();
            }
        }
    }

    record Flag(String source, String check, int flags, double vl, String verbose, Instant firstAt, Instant lastAt) { }

    /** A read-only copy for the menu. {@code checks} is most-flagged first, {@code recent} newest first. */
    record Suspect(UUID uuid, String name, long total, Instant lastAt, List<Map.Entry<String, Long>> checks,
                   List<Flag> recent) {

        String topCheck() {
            return checks.isEmpty() ? "Unknown" : checks.getFirst().getKey();
        }
    }

    private final HyzenCore plugin;
    private final FlagRepository repository;
    private final int retentionDays;
    private final long flushSeconds;
    private final ReentrantLock io = new ReentrantLock();

    private Map<UUID, Record> records = new HashMap<>();
    private Map<String, Entry> pending = new LinkedHashMap<>();
    private final List<Entry> retry = new ArrayList<>();
    private volatile boolean running;
    private volatile long lastComplaint;

    FlagLog(HyzenCore plugin, FlagRepository repository, int retentionDays, long flushSeconds) {
        this.plugin = plugin;
        this.repository = repository;
        this.retentionDays = retentionDays;
        this.flushSeconds = Math.max(1, flushSeconds);
    }

    void start() {
        running = true;
        Schedulers.async(plugin, this::resyncThenReschedule);
        Schedulers.asyncLater(plugin, this::flushThenReschedule, flushSeconds, TimeUnit.SECONDS);
    }

    /** Stops the timers and writes what is still buffered, on the calling thread. */
    void stop() {
        running = false;
        io.lock();
        try {
            flushLocked();
        } finally {
            io.unlock();
        }
    }

    /** Thread-safe. Returns how many times this player has now failed {@code check}. */
    long record(UUID uuid, String name, String source, String check, double vl, String verbose) {
        Instant now = Instant.now();
        String detail = verbose == null ? "" : verbose.length() > MAX_VERBOSE ? verbose.substring(0, MAX_VERBOSE) : verbose;
        synchronized (this) {
            Record record = records.computeIfAbsent(uuid, key -> new Record());
            record.add(name, check, 1, now);
            String key = uuid + "|" + source + "|" + check;
            Entry entry = pending.get(key);
            if (entry == null) {
                entry = new Entry(uuid, name, source, check, now);
                pending.put(key, entry);
                record.pushRecent(entry);
            }
            entry.flags++;
            entry.vl = Math.max(entry.vl, vl);
            entry.verbose = detail;
            entry.lastAt = now;
            return record.checks.get(check);
        }
    }

    synchronized List<Suspect> suspects() {
        List<Suspect> out = new ArrayList<>(records.size());
        for (Map.Entry<UUID, Record> entry : records.entrySet()) {
            out.add(view(entry.getKey(), entry.getValue()));
        }
        return out;
    }

    synchronized Suspect suspect(UUID uuid) {
        Record record = records.get(uuid);
        return record == null ? null : view(uuid, record);
    }

    synchronized Suspect find(String name) {
        for (Map.Entry<UUID, Record> entry : records.entrySet()) {
            if (name.equalsIgnoreCase(entry.getValue().name)) {
                return view(entry.getKey(), entry.getValue());
            }
        }
        return null;
    }

    /** Forgets the player now, then deletes their rows once any write in flight has finished. */
    void clear(UUID uuid) {
        forget(uuid);
        if (repository == null) {
            return;
        }
        Schedulers.async(plugin, () -> {
            io.lock();
            try {
                forget(uuid);
                repository.delete(uuid);
            } catch (SQLException failed) {
                complain("Anticheat: could not delete the flags of " + uuid + ": " + failed.getMessage());
            } finally {
                io.unlock();
            }
        });
    }

    private synchronized void forget(UUID uuid) {
        records.remove(uuid);
        pending.values().removeIf(entry -> entry.uuid.equals(uuid));
        retry.removeIf(entry -> entry.uuid.equals(uuid));
    }

    private static Suspect view(UUID uuid, Record record) {
        List<Map.Entry<String, Long>> checks = new ArrayList<>(record.checks.entrySet().stream()
                .map(entry -> Map.entry(entry.getKey(), entry.getValue())).toList());
        checks.sort(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()));
        List<Flag> recent = new ArrayList<>(record.recent.size());
        for (Entry entry : record.recent) {
            recent.add(entry.view());
        }
        recent.sort(Comparator.comparing(Flag::lastAt).reversed());
        return new Suspect(uuid, record.name, record.total, record.lastAt, List.copyOf(checks), List.copyOf(recent));
    }

    private void flushThenReschedule() {
        if (!running) {
            return;
        }
        io.lock();
        try {
            flushLocked();
        } finally {
            io.unlock();
        }
        if (running) {
            Schedulers.asyncLater(plugin, this::flushThenReschedule, flushSeconds, TimeUnit.SECONDS);
        }
    }

    private void flushLocked() {
        List<Entry> batch;
        synchronized (this) {
            if (pending.isEmpty() && retry.isEmpty()) {
                return;
            }
            batch = new ArrayList<>(retry);
            retry.clear();
            batch.addAll(pending.values());
            pending = new LinkedHashMap<>();
        }
        if (repository == null) {
            return;
        }
        List<FlagRepository.Row> rows = batch.stream().map(Entry::row).toList();
        try {
            repository.insert(rows);
        } catch (SQLException failed) {
            synchronized (this) {
                for (Entry entry : batch) {
                    if (retry.size() < MAX_RETRY) {
                        retry.add(entry);
                    }
                }
            }
            complain("Anticheat: could not save " + rows.size() + " flag row(s), retrying: " + failed.getMessage());
        }
    }

    private void resyncThenReschedule() {
        if (!running) {
            return;
        }
        resync();
        if (running) {
            Schedulers.asyncLater(plugin, this::resyncThenReschedule, RESYNC_HOURS, TimeUnit.HOURS);
        }
    }

    /** Drops rows past retention and rebuilds memory from the table plus whatever is not saved yet. */
    private void resync() {
        if (repository == null) {
            return;
        }
        io.lock();
        try {
            flushLocked();
            int purged = retentionDays > 0 ? repository.purge(retentionDays) : 0;
            List<FlagRepository.Total> totals = repository.totals(retentionDays);
            List<FlagRepository.Row> recent = repository.recent(retentionDays, RECENT);
            synchronized (this) {
                Map<UUID, Record> fresh = new HashMap<>();
                for (FlagRepository.Total total : totals) {
                    fresh.computeIfAbsent(total.uuid(), key -> new Record())
                            .add(total.name(), total.check(), total.flags(), total.lastAt());
                }
                for (FlagRepository.Row row : recent) {
                    Record record = fresh.get(row.uuid());
                    if (record != null) {
                        record.recent.addLast(Entry.of(row));
                    }
                }
                List<Entry> unsaved = new ArrayList<>(retry);
                unsaved.addAll(pending.values());
                unsaved.sort(Comparator.comparing(entry -> entry.firstAt));
                for (Entry entry : unsaved) {
                    Record record = fresh.computeIfAbsent(entry.uuid, key -> new Record());
                    record.add(entry.name, entry.check, entry.flags, entry.lastAt);
                    record.pushRecent(entry);
                }
                records = fresh;
            }
            if (purged > 0) {
                plugin.getLogger().info("Anticheat: dropped " + purged + " flag row(s) older than "
                        + retentionDays + " days.");
            }
        } catch (SQLException failed) {
            complain("Anticheat: could not load flag history: " + failed.getMessage());
        } finally {
            io.unlock();
        }
    }

    private void complain(String message) {
        long now = System.currentTimeMillis();
        if (now - lastComplaint > 60_000L) {
            lastComplaint = now;
            plugin.getLogger().warning(message);
        }
    }
}
