package com.hyzensmp.core.module.anticheat;

import com.hyzensmp.core.storage.Database;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** {@code anticheat_flags} (migration 013). Every call blocks, so callers run it on the async pool. */
final class FlagRepository {

    record Row(UUID uuid, String name, String source, String check, int flags, double vl, String verbose,
               Instant firstAt, Instant lastAt) { }

    record Total(UUID uuid, String name, String source, String check, long flags, Instant lastAt) { }

    private static final String WINDOW = "(? <= 0 OR last_at >= now() - make_interval(days => ?))";

    private final Database database;

    FlagRepository(Database database) {
        this.database = database;
    }

    void insert(List<Row> rows) throws SQLException {
        if (rows.isEmpty()) {
            return;
        }
        database.blocking(connection -> {
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO anticheat_flags "
                    + "(uuid, name, source, check_name, flags, vl, detail, first_at, last_at) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                for (Row row : rows) {
                    insert.setObject(1, row.uuid());
                    insert.setString(2, row.name());
                    insert.setString(3, row.source());
                    insert.setString(4, row.check());
                    insert.setInt(5, row.flags());
                    insert.setDouble(6, row.vl());
                    insert.setString(7, row.verbose());
                    insert.setTimestamp(8, Timestamp.from(row.firstAt()));
                    insert.setTimestamp(9, Timestamp.from(row.lastAt()));
                    insert.addBatch();
                }
                insert.executeBatch();
            }
            return null;
        });
    }

    int delete(UUID uuid) throws SQLException {
        return database.blocking(connection -> {
            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM anticheat_flags WHERE uuid = ?")) {
                delete.setObject(1, uuid);
                return delete.executeUpdate();
            }
        });
    }

    int purge(int retentionDays) throws SQLException {
        return database.blocking(connection -> {
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM anticheat_flags WHERE last_at < now() - make_interval(days => ?)")) {
                delete.setInt(1, retentionDays);
                return delete.executeUpdate();
            }
        });
    }

    List<Total> totals(int retentionDays) throws SQLException {
        return database.blocking(connection -> {
            try (PreparedStatement select = connection.prepareStatement("SELECT uuid, source, check_name, "
                    + "sum(flags) AS flags, max(last_at) AS last_at, (array_agg(name ORDER BY last_at DESC))[1] AS name "
                    + "FROM anticheat_flags WHERE " + WINDOW + " GROUP BY uuid, source, check_name")) {
                select.setInt(1, retentionDays);
                select.setInt(2, retentionDays);
                List<Total> out = new ArrayList<>();
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        out.add(new Total(rows.getObject("uuid", UUID.class), rows.getString("name"),
                                rows.getString("source"), rows.getString("check_name"), rows.getLong("flags"),
                                rows.getTimestamp("last_at").toInstant()));
                    }
                }
                return out;
            }
        });
    }

    /** The newest {@code perPlayer} rows of every player, newest first within each player. */
    List<Row> recent(int retentionDays, int perPlayer) throws SQLException {
        return database.blocking(connection -> {
            try (PreparedStatement select = connection.prepareStatement("SELECT * FROM (SELECT uuid, name, source, "
                    + "check_name, flags, vl, detail, first_at, last_at, row_number() OVER "
                    + "(PARTITION BY uuid ORDER BY last_at DESC, id DESC) AS n FROM anticheat_flags WHERE " + WINDOW
                    + ") ranked WHERE n <= ? ORDER BY uuid, n")) {
                select.setInt(1, retentionDays);
                select.setInt(2, retentionDays);
                select.setInt(3, perPlayer);
                List<Row> out = new ArrayList<>();
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        out.add(new Row(rows.getObject("uuid", UUID.class), rows.getString("name"),
                                rows.getString("source"), rows.getString("check_name"), rows.getInt("flags"),
                                rows.getDouble("vl"), rows.getString("detail"),
                                rows.getTimestamp("first_at").toInstant(), rows.getTimestamp("last_at").toInstant()));
                    }
                }
                return out;
            }
        });
    }
}
