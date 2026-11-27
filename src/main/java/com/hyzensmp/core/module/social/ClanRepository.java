package com.hyzensmp.core.module.social;

import com.hyzensmp.core.module.economy.EconomyService;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Every clan query. Callers run the writes through {@link SerialWrites}. */
final class ClanRepository {

    enum Outcome { OK, IN_CLAN, NAME_TAKEN, TAG_TAKEN, INSUFFICIENT_FUNDS, NOT_READY, GONE, FULL, NOT_MEMBER, OWNER }

    record Created(Outcome outcome, long id) { }

    private ClanRepository() {
    }

    static Map<Long, Clan> loadAll(Connection connection) throws SQLException {
        Map<Long, Clan> clans = new HashMap<>();
        Map<Long, Map<UUID, String>> members = new HashMap<>();
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT m.clan_id, m.uuid, p.name FROM hyzen_clan_members m LEFT JOIN hyzen_players p ON p.uuid = m.uuid");
             ResultSet rows = select.executeQuery()) {
            while (rows.next()) {
                String name = rows.getString(3);
                members.computeIfAbsent(rows.getLong(1), k -> new HashMap<>())
                        .put(rows.getObject(2, UUID.class), name == null ? "?" : name);
            }
        }
        try (PreparedStatement select = connection.prepareStatement("SELECT id, name, tag, owner FROM hyzen_clans");
             ResultSet rows = select.executeQuery()) {
            while (rows.next()) {
                long id = rows.getLong(1);
                clans.put(id, new Clan(id, rows.getString(2), rows.getString(3), rows.getObject(4, UUID.class),
                        members.getOrDefault(id, Map.of())));
            }
        }
        return clans;
    }

    /** Nothing is written before the debit, and every failure after it throws, so a refused create never keeps the money. */
    static Created create(Connection connection, UUID owner, String ownerName, String name, String tag, BigDecimal cost,
                          EconomyService economy) throws SQLException {
        if (exists(connection, "SELECT 1 FROM hyzen_clan_members WHERE uuid = ?", owner)) {
            return new Created(Outcome.IN_CLAN, 0);
        }
        if (existsText(connection, "SELECT 1 FROM hyzen_clans WHERE lower(name) = lower(?)", name)) {
            return new Created(Outcome.NAME_TAKEN, 0);
        }
        if (existsText(connection, "SELECT 1 FROM hyzen_clans WHERE lower(tag) = lower(?)", tag)) {
            return new Created(Outcome.TAG_TAKEN, 0);
        }
        if (cost.signum() > 0) {
            if (economy == null) {
                return new Created(Outcome.NOT_READY, 0);
            }
            EconomyService.Result paid = economy.debit(connection, owner, cost);
            if (paid != EconomyService.Result.OK) {
                return new Created(paid == EconomyService.Result.INSUFFICIENT_FUNDS ? Outcome.INSUFFICIENT_FUNDS : Outcome.NOT_READY, 0);
            }
        }
        long id;
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO hyzen_clans (name, tag, owner, cost) VALUES (?, ?, ?, ?) RETURNING id")) {
            insert.setString(1, name);
            insert.setString(2, tag);
            insert.setObject(3, owner);
            insert.setBigDecimal(4, cost);
            try (ResultSet rows = insert.executeQuery()) {
                rows.next();
                id = rows.getLong(1);
            }
        }
        insertMember(connection, id, owner, ownerName);
        return new Created(Outcome.OK, id);
    }

    static Outcome join(Connection connection, long clanId, UUID player, String playerName, int maxMembers) throws SQLException {
        try (PreparedStatement lock = connection.prepareStatement("SELECT 1 FROM hyzen_clans WHERE id = ? FOR UPDATE")) {
            lock.setLong(1, clanId);
            try (ResultSet rows = lock.executeQuery()) {
                if (!rows.next()) {
                    return Outcome.GONE;
                }
            }
        }
        if (exists(connection, "SELECT 1 FROM hyzen_clan_members WHERE uuid = ?", player)) {
            return Outcome.IN_CLAN;
        }
        try (PreparedStatement count = connection.prepareStatement("SELECT COUNT(*) FROM hyzen_clan_members WHERE clan_id = ?")) {
            count.setLong(1, clanId);
            try (ResultSet rows = count.executeQuery()) {
                rows.next();
                if (rows.getInt(1) >= maxMembers) {
                    return Outcome.FULL;
                }
            }
        }
        insertMember(connection, clanId, player, playerName);
        return Outcome.OK;
    }

    /** The owner is never removed this way: they disband instead. */
    static Outcome removeMember(Connection connection, long clanId, UUID player) throws SQLException {
        try (PreparedStatement delete = connection.prepareStatement(
                "DELETE FROM hyzen_clan_members m USING hyzen_clans c WHERE m.uuid = ? AND m.clan_id = ? "
                        + "AND c.id = m.clan_id AND c.owner <> m.uuid")) {
            delete.setObject(1, player);
            delete.setLong(2, clanId);
            return delete.executeUpdate() > 0 ? Outcome.OK : Outcome.NOT_MEMBER;
        }
    }

    static Outcome disband(Connection connection, long clanId) throws SQLException {
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM hyzen_clans WHERE id = ?")) {
            delete.setLong(1, clanId);
            return delete.executeUpdate() > 0 ? Outcome.OK : Outcome.GONE;
        }
    }

    /** A unique index that a refused create hit despite the pre-checks, read from the error. */
    static Outcome conflict(Throwable error) {
        Throwable cause = error;
        while (cause != null && !(cause instanceof SQLException)) {
            cause = cause.getCause();
        }
        if (!(cause instanceof SQLException sql) || !"23505".equals(sql.getSQLState()) || sql.getMessage() == null) {
            return null;
        }
        String message = sql.getMessage();
        if (message.contains("\"hyzen_clans_name\"")) {
            return Outcome.NAME_TAKEN;
        }
        if (message.contains("\"hyzen_clans_tag\"")) {
            return Outcome.TAG_TAKEN;
        }
        return Outcome.IN_CLAN;
    }

    private static void insertMember(Connection connection, long clanId, UUID player, String name) throws SQLException {
        FriendRepository.recordPlayer(connection, player, name, false);
        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO hyzen_clan_members (uuid, clan_id) VALUES (?, ?)")) {
            insert.setObject(1, player);
            insert.setLong(2, clanId);
            insert.executeUpdate();
        }
    }

    private static boolean exists(Connection connection, String sql, UUID player) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(sql)) {
            select.setObject(1, player);
            try (ResultSet rows = select.executeQuery()) {
                return rows.next();
            }
        }
    }

    private static boolean existsText(Connection connection, String sql, String value) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(sql)) {
            select.setString(1, value);
            try (ResultSet rows = select.executeQuery()) {
                return rows.next();
            }
        }
    }
}
