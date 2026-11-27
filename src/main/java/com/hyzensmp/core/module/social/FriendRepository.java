package com.hyzensmp.core.module.social;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Every friend query. Callers run the writes through {@link SerialWrites}, so no two of them overlap. */
final class FriendRepository {

    enum Outcome { SENT, ACCEPTED, ALREADY_FRIENDS, ALREADY_SENT, UNKNOWN_PLAYER, SELF, SELF_FULL, OTHER_FULL, TOO_MANY_REQUESTS, NONE, REMOVED, CANCELLED }

    record Result(Outcome outcome, UUID other, String name) {

        static Result of(Outcome outcome) {
            return new Result(outcome, null, null);
        }
    }

    record Entry(UUID uuid, String name, Instant when) { }

    record Loaded(Map<UUID, String> friends, int incoming) { }

    record Overview(List<Entry> friends, List<Entry> incoming) { }

    private record Named(UUID uuid, String name) { }

    static void recordPlayer(Connection connection, UUID uuid, String name) throws SQLException {
        recordPlayer(connection, uuid, name, true);
    }

    /** {@code seen} false for a vanished player, so the menu's "last seen" does not show they came on. */
    static void recordPlayer(Connection connection, UUID uuid, String name, boolean seen) throws SQLException {
        try (PreparedStatement upsert = connection.prepareStatement(
                "INSERT INTO hyzen_players (uuid, name, seen_at) VALUES (?, ?, now()) "
                        + "ON CONFLICT (uuid) DO UPDATE SET name = EXCLUDED.name"
                        + (seen ? ", seen_at = now()" : ""))) {
            upsert.setObject(1, uuid);
            upsert.setString(2, name);
            upsert.executeUpdate();
        }
    }

    static Loaded load(Connection connection, UUID player) throws SQLException {
        Map<UUID, String> friends = new HashMap<>();
        try (PreparedStatement select = connection.prepareStatement("SELECT f.friend, p.name FROM hyzen_friends f "
                + "LEFT JOIN hyzen_players p ON p.uuid = f.friend WHERE f.player = ?")) {
            select.setObject(1, player);
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    String name = rows.getString(2);
                    friends.put(rows.getObject(1, UUID.class), name == null ? "?" : name);
                }
            }
        }
        try (PreparedStatement count = connection.prepareStatement("SELECT COUNT(*) FROM hyzen_friend_requests WHERE target = ?")) {
            count.setObject(1, player);
            try (ResultSet rows = count.executeQuery()) {
                rows.next();
                return new Loaded(friends, rows.getInt(1));
            }
        }
    }

    /** A request to someone who already asked you is an accept. */
    static Result request(Connection connection, UUID sender, UUID onlineTarget, String typedName,
                          int maxFriends, int maxRequests) throws SQLException {
        Named target = onlineTarget != null ? new Named(onlineTarget, typedName) : byName(connection, typedName);
        if (target == null) {
            return Result.of(Outcome.UNKNOWN_PLAYER);
        }
        if (target.uuid().equals(sender)) {
            return Result.of(Outcome.SELF);
        }
        if (areFriends(connection, sender, target.uuid())) {
            return new Result(Outcome.ALREADY_FRIENDS, target.uuid(), target.name());
        }
        if (exists(connection, "SELECT 1 FROM hyzen_friend_requests WHERE sender = ? AND target = ?", target.uuid(), sender)) {
            Result result = befriend(connection, sender, target, maxFriends);
            if (result.outcome() == Outcome.ACCEPTED) {
                deleteRequest(connection, target.uuid(), sender);
            }
            return result;
        }
        if (exists(connection, "SELECT 1 FROM hyzen_friend_requests WHERE sender = ? AND target = ?", sender, target.uuid())) {
            return new Result(Outcome.ALREADY_SENT, target.uuid(), target.name());
        }
        if (count(connection, "SELECT COUNT(*) FROM hyzen_friends WHERE player = ?", sender) >= maxFriends) {
            return new Result(Outcome.SELF_FULL, target.uuid(), target.name());
        }
        if (count(connection, "SELECT COUNT(*) FROM hyzen_friend_requests WHERE sender = ?", sender) >= maxRequests) {
            return new Result(Outcome.TOO_MANY_REQUESTS, target.uuid(), target.name());
        }
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO hyzen_friend_requests (sender, target) VALUES (?, ?)")) {
            insert.setObject(1, sender);
            insert.setObject(2, target.uuid());
            insert.executeUpdate();
        }
        return new Result(Outcome.SENT, target.uuid(), target.name());
    }

    static Result accept(Connection connection, UUID player, String senderName, int maxFriends) throws SQLException {
        Named sender = incomingByName(connection, player, senderName);
        if (sender == null) {
            return Result.of(Outcome.NONE);
        }
        Result result = befriend(connection, player, sender, maxFriends);
        if (result.outcome() == Outcome.ACCEPTED) {
            deleteRequest(connection, sender.uuid(), player);
        }
        return result;
    }

    static Result deny(Connection connection, UUID player, String senderName) throws SQLException {
        Named sender = incomingByName(connection, player, senderName);
        if (sender == null || !deleteRequest(connection, sender.uuid(), player)) {
            return Result.of(Outcome.NONE);
        }
        return new Result(Outcome.REMOVED, sender.uuid(), sender.name());
    }

    /** Ends a friendship, or takes back a request you sent. */
    static Result remove(Connection connection, UUID player, String otherName) throws SQLException {
        Named other = byName(connection, otherName);
        if (other == null) {
            return Result.of(Outcome.NONE);
        }
        try (PreparedStatement delete = connection.prepareStatement(
                "DELETE FROM hyzen_friends WHERE (player = ? AND friend = ?) OR (player = ? AND friend = ?)")) {
            delete.setObject(1, player);
            delete.setObject(2, other.uuid());
            delete.setObject(3, other.uuid());
            delete.setObject(4, player);
            if (delete.executeUpdate() > 0) {
                return new Result(Outcome.REMOVED, other.uuid(), other.name());
            }
        }
        if (deleteRequest(connection, player, other.uuid())) {
            return new Result(Outcome.CANCELLED, other.uuid(), other.name());
        }
        return Result.of(Outcome.NONE);
    }

    static Overview overview(Connection connection, UUID player) throws SQLException {
        return new Overview(
                entries(connection, "SELECT f.friend, p.name, p.seen_at FROM hyzen_friends f "
                        + "LEFT JOIN hyzen_players p ON p.uuid = f.friend WHERE f.player = ? ORDER BY lower(p.name)", player),
                entries(connection, "SELECT r.sender, p.name, r.sent_at FROM hyzen_friend_requests r "
                        + "LEFT JOIN hyzen_players p ON p.uuid = r.sender WHERE r.target = ? ORDER BY r.sent_at DESC", player));
    }

    private static Result befriend(Connection connection, UUID player, Named other, int maxFriends) throws SQLException {
        if (count(connection, "SELECT COUNT(*) FROM hyzen_friends WHERE player = ?", player) >= maxFriends) {
            return new Result(Outcome.SELF_FULL, other.uuid(), other.name());
        }
        if (count(connection, "SELECT COUNT(*) FROM hyzen_friends WHERE player = ?", other.uuid()) >= maxFriends) {
            return new Result(Outcome.OTHER_FULL, other.uuid(), other.name());
        }
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO hyzen_friends (player, friend) VALUES (?, ?), (?, ?) ON CONFLICT DO NOTHING")) {
            insert.setObject(1, player);
            insert.setObject(2, other.uuid());
            insert.setObject(3, other.uuid());
            insert.setObject(4, player);
            insert.executeUpdate();
        }
        deleteRequest(connection, player, other.uuid());
        return new Result(Outcome.ACCEPTED, other.uuid(), other.name());
    }

    private static Named byName(Connection connection, String name) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT uuid, name FROM hyzen_players WHERE lower(name) = lower(?) ORDER BY seen_at DESC LIMIT 1")) {
            select.setString(1, name);
            try (ResultSet rows = select.executeQuery()) {
                return rows.next() ? new Named(rows.getObject(1, UUID.class), rows.getString(2)) : null;
            }
        }
    }

    private static Named incomingByName(Connection connection, UUID player, String name) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT r.sender, p.name FROM hyzen_friend_requests r JOIN hyzen_players p ON p.uuid = r.sender "
                        + "WHERE r.target = ? AND lower(p.name) = lower(?) LIMIT 1")) {
            select.setObject(1, player);
            select.setString(2, name);
            try (ResultSet rows = select.executeQuery()) {
                return rows.next() ? new Named(rows.getObject(1, UUID.class), rows.getString(2)) : null;
            }
        }
    }

    private static boolean areFriends(Connection connection, UUID a, UUID b) throws SQLException {
        return exists(connection, "SELECT 1 FROM hyzen_friends WHERE player = ? AND friend = ?", a, b);
    }

    private static boolean deleteRequest(Connection connection, UUID sender, UUID target) throws SQLException {
        try (PreparedStatement delete = connection.prepareStatement(
                "DELETE FROM hyzen_friend_requests WHERE sender = ? AND target = ?")) {
            delete.setObject(1, sender);
            delete.setObject(2, target);
            return delete.executeUpdate() > 0;
        }
    }

    private static boolean exists(Connection connection, String sql, UUID a, UUID b) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(sql)) {
            select.setObject(1, a);
            select.setObject(2, b);
            try (ResultSet rows = select.executeQuery()) {
                return rows.next();
            }
        }
    }

    private static int count(Connection connection, String sql, UUID player) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(sql)) {
            select.setObject(1, player);
            try (ResultSet rows = select.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private static List<Entry> entries(Connection connection, String sql, UUID player) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(sql)) {
            select.setObject(1, player);
            List<Entry> out = new ArrayList<>();
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    Timestamp when = rows.getTimestamp(3);
                    out.add(new Entry(rows.getObject(1, UUID.class), rows.getString(2), when == null ? null : when.toInstant()));
                }
            }
            return out;
        }
    }
}
