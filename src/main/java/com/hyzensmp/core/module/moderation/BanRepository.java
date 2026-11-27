package com.hyzensmp.core.module.moderation;

import com.hyzensmp.core.storage.Database;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Every ban query. Futures resolve on the async pool. */
final class BanRepository {

    private static final String COLUMNS = "id, banned, banned_name, reason, staff, staff_name, issued_at, "
            + "expires_at, lifted_at, lifted_by_name, lift_kind";
    private static final String STILL_ACTIVE = "lifted_at IS NULL AND (expires_at IS NULL OR expires_at > now())";

    record Issued(Ban ban, boolean replaced) {
    }

    /** {@code ban} is null when the player is not banned; {@code lifted} is false when it was refused. */
    record Unban(Ban ban, boolean lifted) {
    }

    record History(List<Ban> bans, int total) {
    }

    record OpenNames(List<String> banned, List<String> staff) {
    }

    private final Database database;

    BanRepository(Database database) {
        this.database = database;
    }

    /** {@code ban} is null when an open blacklist stands and the issuer may not replace one. */
    CompletableFuture<Issued> ban(UUID banned, String bannedName, String reason, UUID staff, String staffName,
                                  Duration length, boolean mayReplacePermanent) {
        return database.transaction(connection -> {
            lockPlayer(connection, banned);
            if (!mayReplacePermanent) {
                Ban open = active(connection, banned, true);
                if (open != null && open.permanent()) {
                    return new Issued(null, false);
                }
            }
            boolean replaced = false;
            try (PreparedStatement close = connection.prepareStatement(
                    "UPDATE hyzen_bans SET "
                            + "lift_kind = CASE WHEN expires_at <= now() THEN 'EXPIRED' ELSE 'REPLACED' END, "
                            + "lifted_by = CASE WHEN expires_at <= now() THEN NULL ELSE ?::uuid END, "
                            + "lifted_by_name = CASE WHEN expires_at <= now() THEN NULL ELSE ?::text END, "
                            + "lifted_at = CASE WHEN expires_at <= now() THEN expires_at ELSE now() END "
                            + "WHERE banned = ? AND lifted_at IS NULL RETURNING lift_kind")) {
                close.setObject(1, staff);
                close.setString(2, staffName);
                close.setObject(3, banned);
                try (ResultSet rows = close.executeQuery()) {
                    while (rows.next()) {
                        replaced |= "REPLACED".equals(rows.getString(1));
                    }
                }
            }
            String expiry = length == null ? "NULL" : "now() + ?::bigint * interval '1 second'";
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO hyzen_bans (banned, banned_name, reason, staff, staff_name, expires_at) "
                            + "VALUES (?, ?, ?, ?, ?, " + expiry + ") RETURNING " + COLUMNS)) {
                insert.setObject(1, banned);
                insert.setString(2, bannedName);
                insert.setString(3, reason);
                insert.setObject(4, staff);
                insert.setString(5, staffName);
                if (length != null) {
                    insert.setLong(6, length.toSeconds());
                }
                try (ResultSet rows = insert.executeQuery()) {
                    rows.next();
                    return new Issued(read(rows), replaced);
                }
            }
        });
    }

    /** Blocks: only for the pre-login check, which already runs off the main thread. */
    Ban activeBlocking(UUID banned) throws SQLException {
        return database.blocking(connection -> active(connection, banned, false));
    }

    CompletableFuture<Unban> unban(UUID banned, UUID by, String byName, String reason, boolean mayLiftPermanent) {
        return database.transaction(connection -> {
            lockPlayer(connection, banned);
            Ban ban = active(connection, banned, true);
            if (ban == null) {
                return new Unban(null, false);
            }
            if (ban.permanent() && !mayLiftPermanent) {
                return new Unban(ban, false);
            }
            try (PreparedStatement lift = connection.prepareStatement(
                    "UPDATE hyzen_bans SET lifted_at = now(), lifted_by = ?, lifted_by_name = ?, "
                            + "lift_kind = 'MANUAL', lift_reason = ? WHERE id = ?")) {
                lift.setObject(1, by);
                lift.setString(2, byName);
                lift.setString(3, reason);
                lift.setLong(4, ban.id());
                lift.executeUpdate();
            }
            return new Unban(ban, true);
        });
    }

    /** Lifts every still-active ban {@code staff} issued; a null staff means the console's. Returns who was freed. */
    CompletableFuture<List<String>> rollback(UUID staff, String staffName, UUID by, String byName) {
        return database.transaction(connection -> {
            try (PreparedStatement lift = connection.prepareStatement(
                    "UPDATE hyzen_bans SET lifted_at = now(), lifted_by = ?, lifted_by_name = ?, "
                            + "lift_kind = 'ROLLBACK', lift_reason = ? "
                            + "WHERE " + (staff == null ? "staff IS NULL" : "staff = ?") + " AND " + STILL_ACTIVE
                            + " RETURNING banned_name")) {
                lift.setObject(1, by);
                lift.setString(2, byName);
                lift.setString(3, "Rollback of " + staffName);
                if (staff != null) {
                    lift.setObject(4, staff);
                }
                List<String> freed = new ArrayList<>();
                try (ResultSet rows = lift.executeQuery()) {
                    while (rows.next()) {
                        freed.add(rows.getString(1));
                    }
                }
                return freed;
            }
        });
    }

    CompletableFuture<History> history(UUID banned, int limit) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT " + COLUMNS + ", count(*) OVER () FROM hyzen_bans WHERE banned = ? "
                            + "ORDER BY issued_at DESC, id DESC LIMIT ?")) {
                select.setObject(1, banned);
                select.setInt(2, limit);
                List<Ban> bans = new ArrayList<>();
                int total = 0;
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        bans.add(read(rows));
                        total = rows.getInt(12);
                    }
                }
                return new History(bans, total);
            }
        });
    }

    /** For names the server's user cache has forgotten: the player last recorded under it, banned or banning. */
    CompletableFuture<ModerationModule.Target> nameLookup(String name, boolean asStaff) {
        String column = asStaff ? "staff" : "banned";
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT " + column + ", " + column + "_name FROM hyzen_bans WHERE " + column
                            + " IS NOT NULL AND lower(" + column + "_name) = lower(?) ORDER BY issued_at DESC LIMIT 1")) {
                select.setString(1, name);
                try (ResultSet rows = select.executeQuery()) {
                    return rows.next() ? new ModerationModule.Target(rows.getObject(1, UUID.class), rows.getString(2)) : null;
                }
            }
        });
    }

    CompletableFuture<Integer> countActiveBy(UUID staff) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT count(*) FROM hyzen_bans WHERE " + (staff == null ? "staff IS NULL" : "staff = ?")
                            + " AND " + STILL_ACTIVE)) {
                if (staff != null) {
                    select.setObject(1, staff);
                }
                try (ResultSet rows = select.executeQuery()) {
                    rows.next();
                    return rows.getInt(1);
                }
            }
        });
    }

    CompletableFuture<OpenNames> openNames() {
        return database.read(connection -> {
            List<String> banned = new ArrayList<>();
            List<String> staff = new ArrayList<>();
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT banned_name, staff_name, staff IS NULL FROM hyzen_bans WHERE " + STILL_ACTIVE);
                 ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    banned.add(rows.getString(1));
                    if (!rows.getBoolean(3)) {
                        staff.add(rows.getString(2));
                    }
                }
            }
            return new OpenNames(banned, staff);
        });
    }

    /** Queues bans and unbans of one player behind each other until commit, so they never race the open-row index. */
    private static void lockPlayer(Connection connection, UUID banned) throws SQLException {
        try (PreparedStatement lock = connection.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
            lock.setLong(1, banned.getMostSignificantBits() ^ banned.getLeastSignificantBits());
            lock.execute();
        }
    }

    private static Ban active(Connection connection, UUID banned, boolean lock) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT " + COLUMNS + " FROM hyzen_bans WHERE banned = ? AND " + STILL_ACTIVE
                        + (lock ? " FOR UPDATE" : ""))) {
            select.setObject(1, banned);
            try (ResultSet rows = select.executeQuery()) {
                return rows.next() ? read(rows) : null;
            }
        }
    }

    private static Ban read(ResultSet rows) throws SQLException {
        return new Ban(rows.getLong(1), rows.getObject(2, UUID.class), rows.getString(3), rows.getString(4),
                rows.getObject(5, UUID.class), rows.getString(6), instant(rows.getTimestamp(7)),
                instant(rows.getTimestamp(8)), instant(rows.getTimestamp(9)), rows.getString(10), rows.getString(11));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
