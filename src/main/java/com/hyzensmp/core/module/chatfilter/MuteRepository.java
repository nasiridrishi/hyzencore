package com.hyzensmp.core.module.chatfilter;

import com.hyzensmp.core.storage.Database;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Every mute and warning query. Futures resolve on the async pool. */
final class MuteRepository {

    private static final String COLUMNS = "id, muted, muted_name, reason, staff, staff_name, automatic, issued_at, "
            + "expires_at, lifted_at, lifted_by_name, lift_kind";
    private static final String STILL_ACTIVE = "lifted_at IS NULL AND expires_at > now()";
    private static final String LIVE_WARNING = "player = ? AND mute_id IS NULL "
            + "AND issued_at > now() - ?::bigint * interval '1 second'";
    private static final int LOCK_SPACE = 0x4d757465;

    /** {@code mute} is set when the player is muted after this warning; {@code fresh} when this warning did it. */
    record Warned(int live, Mute mute, boolean fresh) {
    }

    record Issued(Mute mute, boolean replaced) {
    }

    record Record(List<Warning> warnings, int warningTotal, int live, List<Mute> mutes, int muteTotal) {
    }

    private final Database database;

    MuteRepository(Database database) {
        this.database = database;
    }

    CompletableFuture<Warned> warn(UUID player, String name, String source, String word, String content,
                                   int threshold, Duration decay, Duration muteLength, String muteReason,
                                   String filterName) {
        return database.transaction(connection -> {
            lockPlayer(connection, player);
            Mute open = active(connection, player);
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO hyzen_chat_warnings (player, player_name, source, word, content, mute_id) "
                            + "VALUES (?, ?, ?, ?, ?, ?)")) {
                insert.setObject(1, player);
                insert.setString(2, name);
                insert.setString(3, source);
                insert.setString(4, word);
                insert.setString(5, content);
                if (open == null) {
                    insert.setNull(6, Types.BIGINT);
                } else {
                    insert.setLong(6, open.id());
                }
                insert.executeUpdate();
            }
            if (open != null) {
                return new Warned(0, open, false);
            }
            int live;
            try (PreparedStatement count = connection.prepareStatement(
                    "SELECT count(*) FROM hyzen_chat_warnings WHERE " + LIVE_WARNING)) {
                count.setObject(1, player);
                count.setLong(2, decay.toSeconds());
                try (ResultSet rows = count.executeQuery()) {
                    rows.next();
                    live = rows.getInt(1);
                }
            }
            if (live < threshold) {
                return new Warned(live, null, false);
            }
            Mute mute = insertMute(connection, player, name, muteReason, null, filterName, true, muteLength).mute();
            try (PreparedStatement use = connection.prepareStatement(
                    "UPDATE hyzen_chat_warnings SET mute_id = ? WHERE " + LIVE_WARNING)) {
                use.setLong(1, mute.id());
                use.setObject(2, player);
                use.setLong(3, decay.toSeconds());
                use.executeUpdate();
            }
            return new Warned(live, mute, true);
        });
    }

    CompletableFuture<Issued> mute(UUID muted, String mutedName, String reason, UUID staff, String staffName,
                                   Duration length) {
        return database.transaction(connection -> {
            lockPlayer(connection, muted);
            return insertMute(connection, muted, mutedName, reason, staff, staffName, false, length);
        });
    }

    /** The lifted mute, or null when the player was not muted. */
    CompletableFuture<Mute> unmute(UUID muted, UUID by, String byName, String reason) {
        return database.transaction(connection -> {
            lockPlayer(connection, muted);
            Mute mute = active(connection, muted);
            if (mute == null) {
                return null;
            }
            try (PreparedStatement lift = connection.prepareStatement(
                    "UPDATE hyzen_mutes SET lifted_at = now(), lifted_by = ?, lifted_by_name = ?, "
                            + "lift_kind = 'MANUAL', lift_reason = ? WHERE id = ?")) {
                lift.setObject(1, by);
                lift.setString(2, byName);
                lift.setString(3, reason);
                lift.setLong(4, mute.id());
                lift.executeUpdate();
            }
            return mute;
        });
    }

    /** Blocks: only for the pre-login load, which already runs off the main thread. */
    Mute activeBlocking(UUID muted) throws SQLException {
        return database.blocking(connection -> active(connection, muted));
    }

    CompletableFuture<Mute> activeFor(UUID muted) {
        return database.read(connection -> active(connection, muted));
    }

    CompletableFuture<Record> record(UUID player, Duration decay, int warningLimit, int muteLimit) {
        return database.read(connection -> {
            List<Warning> warnings = new ArrayList<>();
            int warningTotal = 0;
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT id, source, word, content, issued_at, mute_id, count(*) OVER () FROM hyzen_chat_warnings "
                            + "WHERE player = ? ORDER BY issued_at DESC, id DESC LIMIT ?")) {
                select.setObject(1, player);
                select.setInt(2, warningLimit);
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        long muteId = rows.getLong(6);
                        Long usedBy = rows.wasNull() ? null : muteId;
                        warnings.add(new Warning(rows.getLong(1), rows.getString(2), rows.getString(3),
                                rows.getString(4), instant(rows.getTimestamp(5)), usedBy));
                        warningTotal = rows.getInt(7);
                    }
                }
            }
            int live;
            try (PreparedStatement count = connection.prepareStatement(
                    "SELECT count(*) FROM hyzen_chat_warnings WHERE " + LIVE_WARNING)) {
                count.setObject(1, player);
                count.setLong(2, decay.toSeconds());
                try (ResultSet rows = count.executeQuery()) {
                    rows.next();
                    live = rows.getInt(1);
                }
            }
            List<Mute> mutes = new ArrayList<>();
            int muteTotal = 0;
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT " + COLUMNS + ", count(*) OVER () FROM hyzen_mutes WHERE muted = ? "
                            + "ORDER BY issued_at DESC, id DESC LIMIT ?")) {
                select.setObject(1, player);
                select.setInt(2, muteLimit);
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        mutes.add(read(rows));
                        muteTotal = rows.getInt(13);
                    }
                }
            }
            return new Record(warnings, warningTotal, live, mutes, muteTotal);
        });
    }

    /** For names the server's user cache has forgotten: the player last warned or muted under it. */
    CompletableFuture<ChatFilterModule.Target> nameLookup(String name) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT uuid, name FROM ("
                            + "SELECT muted AS uuid, muted_name AS name, issued_at FROM hyzen_mutes WHERE lower(muted_name) = lower(?) "
                            + "UNION ALL "
                            + "SELECT player, player_name, issued_at FROM hyzen_chat_warnings WHERE lower(player_name) = lower(?)"
                            + ") known ORDER BY issued_at DESC LIMIT 1")) {
                select.setString(1, name);
                select.setString(2, name);
                try (ResultSet rows = select.executeQuery()) {
                    return rows.next() ? new ChatFilterModule.Target(rows.getObject(1, UUID.class), rows.getString(2)) : null;
                }
            }
        });
    }

    private static Issued insertMute(Connection connection, UUID muted, String mutedName, String reason, UUID staff,
                                     String staffName, boolean automatic, Duration length) throws SQLException {
        boolean replaced = false;
        try (PreparedStatement close = connection.prepareStatement(
                "UPDATE hyzen_mutes SET "
                        + "lift_kind = CASE WHEN expires_at <= now() THEN 'EXPIRED' ELSE 'REPLACED' END, "
                        + "lifted_by = CASE WHEN expires_at <= now() THEN NULL ELSE ?::uuid END, "
                        + "lifted_by_name = CASE WHEN expires_at <= now() THEN NULL ELSE ?::text END, "
                        + "lifted_at = CASE WHEN expires_at <= now() THEN expires_at ELSE now() END "
                        + "WHERE muted = ? AND lifted_at IS NULL RETURNING lift_kind")) {
            close.setObject(1, staff);
            close.setString(2, staffName);
            close.setObject(3, muted);
            try (ResultSet rows = close.executeQuery()) {
                while (rows.next()) {
                    replaced |= "REPLACED".equals(rows.getString(1));
                }
            }
        }
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO hyzen_mutes (muted, muted_name, reason, staff, staff_name, automatic, expires_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, now() + ?::bigint * interval '1 second') RETURNING " + COLUMNS)) {
            insert.setObject(1, muted);
            insert.setString(2, mutedName);
            insert.setString(3, reason);
            insert.setObject(4, staff);
            insert.setString(5, staffName);
            insert.setBoolean(6, automatic);
            insert.setLong(7, length.toSeconds());
            try (ResultSet rows = insert.executeQuery()) {
                rows.next();
                return new Issued(read(rows), replaced);
            }
        }
    }

    /** Queues one player's warnings and mutes behind each other, so a burst of swears mutes once. */
    private static void lockPlayer(Connection connection, UUID player) throws SQLException {
        try (PreparedStatement lock = connection.prepareStatement("SELECT pg_advisory_xact_lock(?, ?)")) {
            lock.setInt(1, LOCK_SPACE);
            lock.setInt(2, player.hashCode());
            lock.execute();
        }
    }

    private static Mute active(Connection connection, UUID muted) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT " + COLUMNS + " FROM hyzen_mutes WHERE muted = ? AND " + STILL_ACTIVE)) {
            select.setObject(1, muted);
            try (ResultSet rows = select.executeQuery()) {
                return rows.next() ? read(rows) : null;
            }
        }
    }

    private static Mute read(ResultSet rows) throws SQLException {
        return new Mute(rows.getLong(1), rows.getObject(2, UUID.class), rows.getString(3), rows.getString(4),
                rows.getObject(5, UUID.class), rows.getString(6), rows.getBoolean(7), instant(rows.getTimestamp(8)),
                instant(rows.getTimestamp(9)), instant(rows.getTimestamp(10)), rows.getString(11), rows.getString(12));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
