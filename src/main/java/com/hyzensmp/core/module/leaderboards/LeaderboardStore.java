package com.hyzensmp.core.module.leaderboards;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** All leaderboard SQL. Every method runs inside the caller's transaction. */
final class LeaderboardStore {

    /** One online player's figures, taken on the server thread. {@code values} follows {@link Category#STATS}. */
    record Sample(UUID uuid, String name, boolean exempt, long[] values) { }

    record PeriodState(String key, Instant startedAt) { }

    private static final String BASELINE_JOINS =
            " LEFT JOIN hyzen_lb_baselines d ON d.period = 'daily' AND d.stat = %1$s AND d.uuid = %2$s.uuid"
            + " LEFT JOIN hyzen_lb_baselines w ON w.period = 'weekly' AND w.stat = %1$s AND w.uuid = %2$s.uuid"
            + " LEFT JOIN hyzen_lb_baselines m ON m.period = 'monthly' AND m.stat = %1$s AND m.uuid = %2$s.uuid";

    private static final String ROWS =
            "SELECT s.uuid, s.stat, s.value::numeric AS value, d.value AS daily, w.value AS weekly, m.value AS monthly"
            + " FROM hyzen_lb_stats s" + BASELINE_JOINS.formatted("s.stat", "s")
            + " UNION ALL"
            + " SELECT b.uuid, 'money', b.amount, d.value, w.value, m.value"
            + " FROM hyzen_balances b" + BASELINE_JOINS.formatted("'money'", "b");

    void write(Connection connection, List<Sample> samples) throws SQLException {
        if (samples.isEmpty()) {
            return;
        }
        try (PreparedStatement player = connection.prepareStatement(
                "INSERT INTO hyzen_lb_players (uuid, name, exempt, seen_at) VALUES (?, ?, ?, now()) "
                        + "ON CONFLICT (uuid) DO UPDATE SET name = EXCLUDED.name, exempt = EXCLUDED.exempt, seen_at = now()");
             PreparedStatement stat = connection.prepareStatement(
                     "INSERT INTO hyzen_lb_stats (uuid, stat, value, updated_at) VALUES (?, ?, ?, now()) "
                             + "ON CONFLICT (uuid, stat) DO UPDATE SET value = EXCLUDED.value, updated_at = now() "
                             + "WHERE hyzen_lb_stats.value IS DISTINCT FROM EXCLUDED.value")) {
            for (Sample sample : samples) {
                player.setObject(1, sample.uuid());
                player.setString(2, sample.name());
                player.setBoolean(3, sample.exempt());
                player.addBatch();
                for (int i = 0; i < Category.STATS.length; i++) {
                    stat.setObject(1, sample.uuid());
                    stat.setString(2, Category.STATS[i].column);
                    stat.setLong(3, sample.values()[i]);
                    stat.addBatch();
                }
            }
            player.executeBatch();
            stat.executeBatch();
        }
    }

    /** A player first seen here gets these as baselines too, or their whole history would count as this period's. */
    int backfill(Connection connection, Map<UUID, long[]> files, Set<UUID> online) throws SQLException {
        Set<UUID> known = new HashSet<>();
        try (PreparedStatement select = connection.prepareStatement("SELECT DISTINCT uuid FROM hyzen_lb_stats");
             ResultSet rows = select.executeQuery()) {
            while (rows.next()) {
                known.add(rows.getObject(1, UUID.class));
            }
        }
        int fresh = 0;
        try (PreparedStatement stat = connection.prepareStatement(
                "INSERT INTO hyzen_lb_stats (uuid, stat, value, updated_at) VALUES (?, ?, ?, now()) "
                        + "ON CONFLICT (uuid, stat) DO UPDATE SET value = EXCLUDED.value, updated_at = now() "
                        + "WHERE hyzen_lb_stats.value IS DISTINCT FROM EXCLUDED.value");
             PreparedStatement baseline = connection.prepareStatement(
                     "INSERT INTO hyzen_lb_baselines (period, stat, uuid, value) VALUES (?, ?, ?, ?) "
                             + "ON CONFLICT DO NOTHING")) {
            for (Map.Entry<UUID, long[]> file : files.entrySet()) {
                UUID uuid = file.getKey();
                if (online.contains(uuid)) {
                    continue;
                }
                boolean isNew = !known.contains(uuid);
                fresh += isNew ? 1 : 0;
                for (int i = 0; i < Category.STATS.length; i++) {
                    stat.setObject(1, uuid);
                    stat.setString(2, Category.STATS[i].column);
                    stat.setLong(3, file.getValue()[i]);
                    stat.addBatch();
                    if (isNew) {
                        for (Period period : Period.RESETTING) {
                            baseline.setString(1, period.id);
                            baseline.setString(2, Category.STATS[i].column);
                            baseline.setObject(3, uuid);
                            baseline.setBigDecimal(4, BigDecimal.valueOf(file.getValue()[i]));
                            baseline.addBatch();
                        }
                    }
                }
            }
            stat.executeBatch();
            baseline.executeBatch();
        }
        return fresh;
    }

    Map<Period, PeriodState> periods(Connection connection) throws SQLException {
        Map<Period, PeriodState> out = new EnumMap<>(Period.class);
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT period, period_key, started_at FROM hyzen_lb_periods");
             ResultSet rows = select.executeQuery()) {
            while (rows.next()) {
                Period period = Period.of(rows.getString("period"));
                if (period != null && period.resets()) {
                    out.put(period, new PeriodState(rows.getString("period_key"),
                            rows.getTimestamp("started_at").toInstant()));
                }
            }
        }
        return out;
    }

    /** Exempt players too: the boards drop them, but a live change needs their baselines if they stop being exempt. */
    List<Boards.Row> rows(Connection connection) throws SQLException {
        List<Boards.Row> out = new ArrayList<>();
        try (PreparedStatement select = connection.prepareStatement(ROWS);
             ResultSet rows = select.executeQuery()) {
            while (rows.next()) {
                Category category = Category.ofColumn(rows.getString(2));
                if (category == null) {
                    continue;
                }
                Map<Period, BigDecimal> baselines = new EnumMap<>(Period.class);
                put(baselines, Period.DAILY, rows.getBigDecimal("daily"));
                put(baselines, Period.WEEKLY, rows.getBigDecimal("weekly"));
                put(baselines, Period.MONTHLY, rows.getBigDecimal("monthly"));
                out.add(new Boards.Row(rows.getObject(1, UUID.class), category, rows.getBigDecimal(3), baselines));
            }
        }
        return out;
    }

    private static void put(Map<Period, BigDecimal> baselines, Period period, BigDecimal value) {
        if (value != null) {
            baselines.put(period, value);
        }
    }

    Map<UUID, String> names(Connection connection) throws SQLException {
        Map<UUID, String> out = new HashMap<>();
        try (PreparedStatement select = connection.prepareStatement("SELECT uuid, name FROM hyzen_lb_players");
             ResultSet rows = select.executeQuery()) {
            while (rows.next()) {
                out.put(rows.getObject(1, UUID.class), rows.getString(2));
            }
        }
        return out;
    }

    Set<UUID> exempt(Connection connection) throws SQLException {
        Set<UUID> out = new HashSet<>();
        try (PreparedStatement select = connection.prepareStatement("SELECT uuid FROM hyzen_lb_players WHERE exempt");
             ResultSet rows = select.executeQuery()) {
            while (rows.next()) {
                out.add(rows.getObject(1, UUID.class));
            }
        }
        return out;
    }

    /** Starts a new period: everyone's current figure becomes their baseline. */
    void rebase(Connection connection, Period period, String key, Instant now) throws SQLException {
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM hyzen_lb_baselines WHERE period = ?");
             PreparedStatement stats = connection.prepareStatement(
                     "INSERT INTO hyzen_lb_baselines (period, stat, uuid, value) SELECT ?, stat, uuid, value FROM hyzen_lb_stats");
             PreparedStatement money = connection.prepareStatement(
                     "INSERT INTO hyzen_lb_baselines (period, stat, uuid, value) SELECT ?, 'money', uuid, amount FROM hyzen_balances");
             PreparedStatement state = connection.prepareStatement(
                     "INSERT INTO hyzen_lb_periods (period, period_key, started_at) VALUES (?, ?, ?) "
                             + "ON CONFLICT (period) DO UPDATE SET period_key = EXCLUDED.period_key, started_at = EXCLUDED.started_at")) {
            delete.setString(1, period.id);
            delete.executeUpdate();
            stats.setString(1, period.id);
            stats.executeUpdate();
            money.setString(1, period.id);
            money.executeUpdate();
            state.setString(1, period.id);
            state.setString(2, key);
            state.setTimestamp(3, Timestamp.from(now));
            state.executeUpdate();
        }
    }

    void record(Connection connection, Period period, String key, Map<Category, List<Boards.Entry>> top, boolean forced)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO hyzen_lb_results (period, period_key, stat, rank, uuid, name, value, forced) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            for (Map.Entry<Category, List<Boards.Entry>> category : top.entrySet()) {
                int rank = 1;
                for (Boards.Entry entry : category.getValue()) {
                    insert.setString(1, period.id);
                    insert.setString(2, key);
                    insert.setString(3, category.getKey().column);
                    insert.setInt(4, rank++);
                    insert.setObject(5, entry.uuid());
                    insert.setString(6, entry.name());
                    insert.setBigDecimal(7, entry.value());
                    insert.setBoolean(8, forced);
                    insert.addBatch();
                }
            }
            insert.executeBatch();
        }
    }
}
