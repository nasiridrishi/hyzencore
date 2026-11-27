package com.hyzensmp.core.dev;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.module.arrival.ArrivalProbe;
import com.hyzensmp.core.module.auction.AuctionModule;
import com.hyzensmp.core.module.auction.GuiProbe;
import com.hyzensmp.core.module.auction.SeedProbe;
import com.hyzensmp.core.module.economy.EconomyModule;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.module.economy.MoneyProbe;
import com.hyzensmp.core.module.auction.SellProbe;
import com.hyzensmp.core.storage.Database;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * TEMPORARY. Storage benchmark and edge-case probe, used to size the auction house before AH3.
 * Delete this package once the AH is proven; nothing in production should depend on it.
 *
 * <p>{@code /dbtest latency|bulk|concurrent|ah|edge|sell|cleanup}
 */
public final class DbBenchCommand extends HyzenCommand {

    private static final String NAMESPACE = "bench";
    private static final int PAGE = 45;

    public DbBenchCommand(HyzenCore plugin) {
        super(plugin, "hyzencore.admin", false);
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        String suite = args.length == 0 ? "help" : args[0].toLowerCase();
        if (suite.equals("sell")) {
            // On the caller's thread, not the worker: building the fixtures touches ItemMeta.
            SellProbe.run(auction(), plugin.database(), DbBenchCommand::log);
            send(sender, "Sell checks done; results are in the console.");
            return;
        }

        if (suite.equals("arrival")) {
            ArrivalProbe.run(plugin, DbBenchCommand::log);
            send(sender, "Arrival listener checked; results are in the console.");
            return;
        }
        if (suite.equals("gui")) {
            GuiProbe.run(plugin, auction(), DbBenchCommand::log);
            send(sender, "GUI construction checked; results are in the console.");
            return;
        }
        if (suite.equals("seed") || suite.equals("unseed")) {
            int count = args.length > 1 ? parse(args[1], 60) : 60;
            AuctionModule auction = auction();
            Thread worker = new Thread(() -> {
                if (suite.equals("seed")) {
                    SeedProbe.run(auction, count, DbBenchCommand::log);
                } else {
                    SeedProbe.clear(auction, DbBenchCommand::log);
                }
            }, "hyzen-seedprobe");
            worker.setDaemon(true);
            worker.start();
            send(sender, "Running '" + suite + "'; results are in the console.");
            return;
        }
        if (suite.equals("money")) {
            if (plugin.modules().get("economy") instanceof EconomyModule module) {
                Thread worker = new Thread(
                        () -> MoneyProbe.run(plugin, module.economy(), DbBenchCommand::log), "hyzen-moneyprobe");
                worker.setDaemon(true);
                worker.start();
            }
            send(sender, "Money checks running; results are in the console.");
            return;
        }

        Database database = plugin.database();
        if (database == null) {
            send(sender, "Not on the PostgreSQL backend; nothing to benchmark.");
            return;
        }
        int size = args.length > 1 ? parse(args[1], 1000) : 1000;
        int threads = args.length > 2 ? parse(args[2], 8) : 8;

        send(sender, "Running '" + suite + "' off-thread. Results go to the console.");
        Thread worker = new Thread(() -> {
            try {
                switch (suite) {
                    case "latency" -> latency(size);
                    case "bulk" -> bulk(size);
                    case "concurrent" -> concurrent(database, size, threads);
                    case "ah" -> auctionShape(database, size);
                    case "audit" -> auditLog(database, size);
                    case "edge" -> edge(database);
                    case "cleanup" -> cleanup(database);
                    default -> log("usage: /dbtest latency|bulk|concurrent|ah|audit|edge|sell|money|gui|arrival|seed|unseed|cleanup [size] [threads]");
                }
            } catch (Throwable failed) {
                log("SUITE FAILED: " + failed);
                for (StackTraceElement element : Arrays.copyOf(failed.getStackTrace(), 4)) {
                    log("    at " + element);
                }
            }
        }, "hyzen-dbbench");
        worker.setDaemon(true);
        worker.start();
    }

    private AuctionModule auction() {
        return plugin.modules().get("auction") instanceof AuctionModule module ? module : null;
    }

    private EconomyService economy() {
        return plugin.modules().get("economy") instanceof EconomyModule module ? module.economy() : null;
    }

    // --- suites ---------------------------------------------------------------------------

    /** Sequential save + load round trips through the real Storage path. */
    private void latency(int count) {
        log("== latency: " + count + " sequential save+load round trips ==");
        long[] writes = new long[count];
        long[] reads = new long[count];
        for (int i = 0; i < count; i++) {
            YamlConfiguration document = new YamlConfiguration();
            document.set("balance", "123.45");
            document.set("iteration", i);
            String id = "lat-" + i;

            long start = System.nanoTime();
            plugin.storage().save(NAMESPACE, id, document).join();
            writes[i] = System.nanoTime() - start;

            start = System.nanoTime();
            plugin.storage().load(NAMESPACE, id).join();
            reads[i] = System.nanoTime() - start;
        }
        report("save", writes);
        report("load", reads);
    }

    /** Sustained write throughput on one thread. */
    private void bulk(int count) {
        log("== bulk: " + count + " sequential writes ==");
        YamlConfiguration document = new YamlConfiguration();
        document.set("balance", "1.00");
        long start = System.nanoTime();
        List<CompletableFuture<Void>> pending = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            pending.add(plugin.storage().save(NAMESPACE, "bulk-" + i, document));
        }
        CompletableFuture.allOf(pending.toArray(new CompletableFuture[0])).join();
        long elapsed = System.nanoTime() - start;
        log(String.format("  %d writes in %.2f s = %.0f ops/s",
                count, elapsed / 1e9, count / (elapsed / 1e9)));
    }

    /** Many threads at once: does the pool queue cleanly or start failing? */
    private void concurrent(Database database, int opsPerThread, int threads) throws Exception {
        log("== concurrent: " + threads + " threads x " + opsPerThread + " ops (pool is 6) ==");
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        long[] slowest = new long[threads];

        List<Thread> workers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int index = t;
            Thread worker = new Thread(() -> {
                ready.countDown();
                try {
                    go.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < opsPerThread; i++) {
                    long start = System.nanoTime();
                    try {
                        database.read(connection -> {
                            try (PreparedStatement select = connection.prepareStatement(
                                    "SELECT count(*) FROM documents WHERE namespace = ?")) {
                                select.setString(1, NAMESPACE);
                                try (ResultSet rows = select.executeQuery()) {
                                    return rows.next() ? rows.getInt(1) : 0;
                                }
                            }
                        }).get(30, TimeUnit.SECONDS);
                        ok.incrementAndGet();
                    } catch (Exception error) {
                        failed.incrementAndGet();
                    }
                    slowest[index] = Math.max(slowest[index], System.nanoTime() - start);
                }
            }, "bench-" + t);
            worker.start();
            workers.add(worker);
        }

        ready.await();
        long start = System.nanoTime();
        go.countDown();
        for (Thread worker : workers) {
            worker.join();
        }
        long elapsed = System.nanoTime() - start;
        long worst = Arrays.stream(slowest).max().orElse(0L);
        log(String.format("  %d ok, %d failed in %.2f s = %.0f ops/s, worst single op %.1f ms",
                ok.get(), failed.get(), elapsed / 1e9, ok.get() / (elapsed / 1e9), worst / 1e6));
    }

    /** The query shape the auction house will actually run, with and without indexes. */
    private void auctionShape(Database database, int rows) throws Exception {
        log("== auction shape: " + rows + " listings ==");
        database.transaction(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS bench_listings");
                statement.execute("CREATE TABLE bench_listings ("
                        + "id BIGSERIAL PRIMARY KEY, seller UUID NOT NULL, item BYTEA NOT NULL,"
                        + "price NUMERIC(18,2) NOT NULL, created_at TIMESTAMPTZ NOT NULL DEFAULT now(),"
                        + "sold BOOLEAN NOT NULL DEFAULT false)");
            }
            return null;
        }).get();

        Random random = new Random(42);
        byte[] blob = new byte[1500];
        random.nextBytes(blob);
        List<UUID> sellers = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            sellers.add(new UUID(random.nextLong(), random.nextLong()));
        }

        long start = System.nanoTime();
        database.transaction(connection -> {
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO bench_listings (seller, item, price) VALUES (?, ?, ?)")) {
                for (int i = 0; i < rows; i++) {
                    insert.setObject(1, sellers.get(i % sellers.size()));
                    insert.setBytes(2, blob);
                    insert.setBigDecimal(3, java.math.BigDecimal.valueOf(random.nextInt(1_000_000) + 1));
                    insert.addBatch();
                    if (i % 5000 == 0) {
                        insert.executeBatch();
                    }
                }
                insert.executeBatch();
            }
            return null;
        }).get();
        long insertNanos = System.nanoTime() - start;
        log(String.format("  insert %d rows in %.2f s = %.0f rows/s",
                rows, insertNanos / 1e9, rows / (insertNanos / 1e9)));

        timeQuery(database, "browse page 1, cheapest first (no index)", 0);
        timeQuery(database, "browse deep page 100 (no index)", 100);
        timeSeller(database, sellers.get(7), "my listings (no index)");

        database.transaction(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE INDEX bench_price ON bench_listings (price) WHERE sold = false");
                statement.execute("CREATE INDEX bench_created ON bench_listings (created_at) WHERE sold = false");
                statement.execute("CREATE INDEX bench_seller ON bench_listings (seller) WHERE sold = false");
                statement.execute("ANALYZE bench_listings");
            }
            return null;
        }).get();
        log("  -- indexes created --");

        timeQuery(database, "browse page 1, cheapest first (indexed)", 0);
        timeQuery(database, "browse deep page 100 (indexed)", 100);
        timeSeller(database, sellers.get(7), "my listings (indexed)");
        countRows(database);
    }

    private void timeQuery(Database database, String what, int page) throws Exception {
        long[] samples = new long[10];
        for (int i = 0; i < samples.length; i++) {
            long start = System.nanoTime();
            database.read(connection -> {
                try (PreparedStatement select = connection.prepareStatement(
                        "SELECT id, seller, price FROM bench_listings WHERE sold = false "
                                + "ORDER BY price ASC LIMIT ? OFFSET ?")) {
                    select.setInt(1, PAGE);
                    select.setInt(2, page * PAGE);
                    try (ResultSet rows = select.executeQuery()) {
                        int seen = 0;
                        while (rows.next()) {
                            seen++;
                        }
                        return seen;
                    }
                }
            }).get();
            samples[i] = System.nanoTime() - start;
        }
        report("  " + what, samples);
    }

    private void timeSeller(Database database, UUID seller, String what) throws Exception {
        long[] samples = new long[10];
        for (int i = 0; i < samples.length; i++) {
            long start = System.nanoTime();
            database.read(connection -> {
                try (PreparedStatement select = connection.prepareStatement(
                        "SELECT id, price FROM bench_listings WHERE seller = ? AND sold = false ORDER BY created_at DESC")) {
                    select.setObject(1, seller);
                    try (ResultSet rows = select.executeQuery()) {
                        int seen = 0;
                        while (rows.next()) {
                            seen++;
                        }
                        return seen;
                    }
                }
            }).get();
            samples[i] = System.nanoTime() - start;
        }
        report("  " + what, samples);
    }

    private void countRows(Database database) throws Exception {
        String size = database.read(connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery(
                         "SELECT pg_size_pretty(pg_total_relation_size('bench_listings'))")) {
                return rows.next() ? rows.getString(1) : "?";
            }
        }).get();
        log("  table size on disk: " + size);
    }

    /**
     * The AH10 transaction log at real scale. This is the only auction house table that reaches
     * millions: active listings stay in the tens of thousands, but the audit log is append-only and
     * kept forever. Rows are generated server-side, so this measures query and index behaviour at
     * scale rather than JDBC insert rate (the 'ah' suite covers that).
     */
    private void auditLog(Database database, int rows) throws Exception {
        log("== audit log: " + rows + " transactions ==");
        database.transaction(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS bench_audit");
                statement.execute("CREATE TABLE bench_audit ("
                        + "id BIGSERIAL PRIMARY KEY, kind SMALLINT NOT NULL, actor UUID NOT NULL,"
                        + "counterparty UUID, price NUMERIC(18,2) NOT NULL, item_key TEXT NOT NULL,"
                        + "created_at TIMESTAMPTZ NOT NULL)");
            }
            return null;
        }).get();

        long start = System.nanoTime();
        database.transaction(connection -> {
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO bench_audit (kind, actor, counterparty, price, item_key, created_at) "
                            + "SELECT (random())::int, "
                            + "('00000000-0000-0000-0000-' || lpad(((random()*5000)::int)::text, 12, '0'))::uuid, "
                            + "('00000000-0000-0000-0000-' || lpad(((random()*5000)::int)::text, 12, '0'))::uuid, "
                            + "(random()*100000)::numeric(18,2), "
                            + "'minecraft:item_' || ((random()*500)::int), "
                            + "now() - (random() * interval '180 days') "
                            + "FROM generate_series(1, ?)")) {
                insert.setInt(1, rows);
                insert.executeUpdate();
            }
            return null;
        }).get();
        log(String.format("  generated %d rows in %.1f s", rows, (System.nanoTime() - start) / 1e9));
        size(database, "bench_audit", "before indexes");

        UUID probe = database.read(connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet found = statement.executeQuery("SELECT actor FROM bench_audit LIMIT 1")) {
                return found.next() ? (UUID) found.getObject(1) : null;
            }
        }).get();

        auditQueries(database, probe, "no index", 3);

        start = System.nanoTime();
        database.transaction(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE INDEX bench_audit_actor ON bench_audit (actor, created_at DESC)");
                statement.execute("CREATE INDEX bench_audit_item ON bench_audit (item_key, created_at DESC)");
                statement.execute("CREATE INDEX bench_audit_time ON bench_audit (created_at DESC)");
                statement.execute("ANALYZE bench_audit");
            }
            return null;
        }).get();
        log(String.format("  built 3 indexes + ANALYZE in %.1f s", (System.nanoTime() - start) / 1e9));

        auditQueries(database, probe, "indexed", 10);
        size(database, "bench_audit", "with indexes");
    }

    private void auditQueries(Database database, UUID actor, String label, int samples) throws Exception {
        time(database, "  history GUI, one player's last 45 (" + label + ")", samples, connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT id, price, item_key FROM bench_audit WHERE actor = ? ORDER BY created_at DESC LIMIT 45")) {
                select.setObject(1, actor);
                return drain(select);
            }
        });
        time(database, "  price history for one item, 30 days (" + label + ")", samples, connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT avg(price), count(*) FROM bench_audit "
                            + "WHERE item_key = 'minecraft:item_42' AND created_at > now() - interval '30 days'")) {
                return drain(select);
            }
        });
        time(database, "  staff sweep, everything in the last 24h (" + label + ")", samples, connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT count(*) FROM bench_audit WHERE created_at > now() - interval '24 hours'")) {
                return drain(select);
            }
        });
    }

    private void time(Database database, String what, int samples,
                      com.hyzensmp.core.storage.SqlFunction<Connection, Integer> work) throws Exception {
        long[] taken = new long[samples];
        for (int i = 0; i < samples; i++) {
            long start = System.nanoTime();
            database.read(work).get();
            taken[i] = System.nanoTime() - start;
        }
        report(what, taken);
    }

    private static int drain(PreparedStatement select) throws SQLException {
        try (ResultSet rows = select.executeQuery()) {
            int seen = 0;
            while (rows.next()) {
                seen++;
            }
            return seen;
        }
    }

    private void size(Database database, String table, String when) throws Exception {
        String pretty = database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT pg_size_pretty(pg_total_relation_size(?))")) {
                select.setString(1, table);
                try (ResultSet rows = select.executeQuery()) {
                    return rows.next() ? rows.getString(1) : "?";
                }
            }
        }).get();
        log("  size " + when + ": " + pretty);
    }

    // --- edge cases -----------------------------------------------------------------------

    private void edge(Database database) throws Exception {
        log("== edge cases ==");
        missingDocument();
        nulByte();
        wideUnicode();
        hugeDocument();
        sameKeyRace();
        rollback(database);
        buyerRace(database);
        poolExhaustion(database);
    }

    private void missingDocument() {
        YamlConfiguration loaded = plugin.storage().load(NAMESPACE, "does-not-exist-" + UUID.randomUUID()).join();
        check("missing document loads empty, not null", loaded != null && loaded.getKeys(false).isEmpty(), "");
    }

    /** Postgres TEXT cannot hold U+0000. Item and home names are player-controlled. */
    private void nulByte() {
        String original = "evil" + (char) 0 + "name";
        YamlConfiguration document = new YamlConfiguration();
        document.set("name", original);
        try {
            plugin.storage().save(NAMESPACE, "nul", document).join();
            Object back = plugin.storage().load(NAMESPACE, "nul").join().get("name");
            check("control character survives as a String", original.equals(back),
                    "came back as " + (back == null ? "null" : back.getClass().getSimpleName()));
        } catch (Exception failed) {
            check("control character survives as a String", false, "REJECTED: " + rootCause(failed));
        }
    }

    private void wideUnicode() {
        String value = "emoji 🧨 cjk 漢字 rtl ‏ combining é";
        YamlConfiguration document = new YamlConfiguration();
        document.set("name", value);
        try {
            plugin.storage().save(NAMESPACE, "unicode", document).join();
            String back = plugin.storage().load(NAMESPACE, "unicode").join().getString("name");
            check("4-byte unicode round trip", value.equals(back), value.equals(back) ? "" : "got: " + back);
        } catch (Exception failed) {
            check("4-byte unicode round trip", false, rootCause(failed));
        }
    }

    /** A player with thousands of homes, or an AH row holding a full shulker. */
    private void hugeDocument() {
        YamlConfiguration document = new YamlConfiguration();
        for (int i = 0; i < 20_000; i++) {
            document.set("homes.home" + i + ".world", "minecraft:overworld");
        }
        String serialised = document.saveToString();
        int bytes = serialised.getBytes(StandardCharsets.UTF_8).length;
        try {
            long start = System.nanoTime();
            plugin.storage().save(NAMESPACE, "huge", document).join();
            long saved = System.nanoTime() - start;
            start = System.nanoTime();
            YamlConfiguration back = plugin.storage().load(NAMESPACE, "huge").join();
            long loaded = System.nanoTime() - start;
            boolean intact = back.getKeys(true).size() == document.getKeys(true).size();
            check(String.format("large document (%.1f MB)", bytes / 1e6), intact,
                    String.format("save %.0f ms, load %.0f ms", saved / 1e6, loaded / 1e6));
        } catch (Exception failed) {
            check("large document", false, rootCause(failed));
        }
    }

    /** Two writers on one key. Last write must win cleanly; neither may corrupt the row. */
    private void sameKeyRace() {
        int writers = 8;
        int each = 50;
        AtomicInteger errors = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(writers);
        for (int w = 0; w < writers; w++) {
            final int id = w;
            Thread thread = new Thread(() -> {
                for (int i = 0; i < each; i++) {
                    YamlConfiguration document = new YamlConfiguration();
                    document.set("writer", id);
                    document.set("iteration", i);
                    try {
                        plugin.storage().save(NAMESPACE, "contended", document).join();
                    } catch (Exception failed) {
                        errors.incrementAndGet();
                    }
                }
                done.countDown();
            });
            thread.start();
        }
        try {
            done.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        YamlConfiguration finalState = plugin.storage().load(NAMESPACE, "contended").join();
        boolean coherent = finalState.contains("writer") && finalState.contains("iteration");
        check(writers * each + " concurrent writes to one key", errors.get() == 0 && coherent,
                errors.get() + " errors, final row " + (coherent ? "coherent" : "CORRUPT"));
    }

    /** A transaction that throws must leave nothing behind. */
    private void rollback(Database database) throws Exception {
        database.transaction(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE IF NOT EXISTS bench_rollback (id INT PRIMARY KEY)");
                statement.execute("DELETE FROM bench_rollback");
            }
            return null;
        }).get();

        try {
            database.transaction(connection -> {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("INSERT INTO bench_rollback (id) VALUES (1)");
                }
                throw new SQLException("deliberate failure after a successful insert");
            }).get();
        } catch (Exception expected) {
            // the point of the test
        }

        int remaining = database.read(connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT count(*) FROM bench_rollback")) {
                return rows.next() ? rows.getInt(1) : -1;
            }
        }).get();
        check("transaction rollback leaves no rows", remaining == 0, "rows after rollback: " + remaining);
    }

    /** The auction house's real hazard: two buyers, one listing, exactly one winner. */
    private void buyerRace(Database database) throws Exception {
        database.transaction(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS bench_race");
                statement.execute("CREATE TABLE bench_race (id INT PRIMARY KEY, sold BOOLEAN NOT NULL DEFAULT false)");
                statement.execute("INSERT INTO bench_race (id) SELECT generate_series(1, 200)");
            }
            return null;
        }).get();

        int buyers = 12;
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger misses = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(buyers);

        for (int b = 0; b < buyers; b++) {
            Thread thread = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int listing = 1; listing <= 200; listing++) {
                    final int target = listing;
                    try {
                        Boolean won = database.transaction(connection -> {
                            try (PreparedStatement lock = connection.prepareStatement(
                                    "SELECT id FROM bench_race WHERE id = ? AND sold = false FOR UPDATE SKIP LOCKED")) {
                                lock.setInt(1, target);
                                try (ResultSet rows = lock.executeQuery()) {
                                    if (!rows.next()) {
                                        return false;
                                    }
                                }
                            }
                            try (PreparedStatement update = connection.prepareStatement(
                                    "UPDATE bench_race SET sold = true WHERE id = ?")) {
                                update.setInt(1, target);
                                update.executeUpdate();
                            }
                            return true;
                        }).get(30, TimeUnit.SECONDS);
                        if (Boolean.TRUE.equals(won)) {
                            wins.incrementAndGet();
                        } else {
                            misses.incrementAndGet();
                        }
                    } catch (Exception failed) {
                        errors.incrementAndGet();
                    }
                }
                done.countDown();
            });
            thread.start();
        }
        go.countDown();
        done.await(180, TimeUnit.SECONDS);

        int sold = database.read(connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT count(*) FROM bench_race WHERE sold")) {
                return rows.next() ? rows.getInt(1) : -1;
            }
        }).get();
        check(buyers + " buyers racing 200 listings: exactly one winner each",
                wins.get() == 200 && sold == 200 && errors.get() == 0,
                wins.get() + " wins, " + misses.get() + " missed, " + errors.get() + " errors, " + sold + " rows sold");
    }

    /** More concurrent work than the pool has connections. Must queue, not fail. */
    private void poolExhaustion(Database database) throws Exception {
        int demand = 40;
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        List<CompletableFuture<Integer>> pending = new ArrayList<>();
        long start = System.nanoTime();
        for (int i = 0; i < demand; i++) {
            pending.add(database.read(connection -> {
                try (Statement statement = connection.createStatement();
                     ResultSet rows = statement.executeQuery("SELECT pg_sleep(0.05), 1")) {
                    return rows.next() ? 1 : 0;
                }
            }));
        }
        for (CompletableFuture<Integer> future : pending) {
            try {
                future.get(60, TimeUnit.SECONDS);
                ok.incrementAndGet();
            } catch (Exception error) {
                failed.incrementAndGet();
            }
        }
        long elapsed = System.nanoTime() - start;
        check(demand + " concurrent 50ms queries against a pool of 6", failed.get() == 0,
                String.format("%d ok, %d failed, wall clock %.2f s", ok.get(), failed.get(), elapsed / 1e9));
    }

    // --- cleanup / helpers ----------------------------------------------------------------

    private void cleanup(Database database) throws Exception {
        int removed = database.transaction(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS bench_listings");
                statement.execute("DROP TABLE IF EXISTS bench_rollback");
                statement.execute("DROP TABLE IF EXISTS bench_race");
                statement.execute("DROP TABLE IF EXISTS bench_audit");
            }
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM documents WHERE namespace = ?")) {
                delete.setString(1, NAMESPACE);
                return delete.executeUpdate();
            }
        }).get();
        int auction = SellProbe.reset(database, DbBenchCommand::log);
        int balances = MoneyProbe.reset(database, economy(), DbBenchCommand::log);
        log("cleanup: dropped bench tables, removed " + removed + " bench documents, "
                + auction + " auction probe row(s), " + balances + " probe balance(s)");
    }

    private static void report(String what, long[] samples) {
        long[] sorted = samples.clone();
        Arrays.sort(sorted);
        double total = 0;
        for (long sample : sorted) {
            total += sample;
        }
        log(String.format("%s: n=%d mean %.2f ms, p50 %.2f, p95 %.2f, max %.2f",
                what, sorted.length, total / sorted.length / 1e6,
                sorted[sorted.length / 2] / 1e6,
                sorted[(int) (sorted.length * 0.95) >= sorted.length ? sorted.length - 1 : (int) (sorted.length * 0.95)] / 1e6,
                sorted[sorted.length - 1] / 1e6));
    }

    private static void check(String what, boolean passed, String detail) {
        log((passed ? "  PASS  " : "  FAIL  ") + what + (detail.isEmpty() ? "" : "  [" + detail + "]"));
    }

    private static String describe(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder out = new StringBuilder();
        for (char c : value.toCharArray()) {
            out.append(c < 32 ? "\\u" + String.format("%04x", (int) c) : c);
        }
        return out.toString();
    }

    private static String rootCause(Throwable failed) {
        Throwable cause = failed;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause.getClass().getSimpleName() + ": " + cause.getMessage();
    }

    private static int parse(String raw, int fallback) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException bad) {
            return fallback;
        }
    }

    private static void log(String line) {
        org.bukkit.Bukkit.getLogger().info("[dbtest] " + line);
    }

    private void send(CommandSender sender, String message) {
        sender.sendMessage(message);
    }

    @Override
    public List<String> onTabComplete(org.bukkit.command.CommandSender sender,
                                      org.bukkit.command.Command command, String alias, String[] args) {
        return args.length == 1
                ? List.of("latency", "bulk", "concurrent", "ah", "audit", "edge", "sell", "money",
                        "gui", "arrival", "seed", "unseed", "cleanup")
                : List.of();
    }
}
