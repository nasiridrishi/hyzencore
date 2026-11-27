package com.hyzensmp.core.module.bounty;

import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.storage.Database;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Every bounty query. Money moves only inside the transaction that changes the rows it backs. */
final class BountyRepository {

    enum Outcome { OK, NONE, SHARED_IP, UNKNOWN_IP }

    record Placed(EconomyService.Result result, BigDecimal pot) { }

    record Claimed(Outcome outcome, BigDecimal total, int placements) {

        static Claimed refused(Outcome outcome) {
            return new Claimed(outcome, BigDecimal.ZERO, 0);
        }
    }

    record Pot(UUID target, String name, BigDecimal total, int placers) { }

    record Removed(int placements, BigDecimal refunded, List<UUID> placers) { }

    private final Database database;

    BountyRepository(Database database) {
        this.database = database;
    }

    /** Debit first: a placer who cannot pay leaves no row behind. */
    CompletableFuture<Placed> place(UUID target, String targetName, UUID placer, String placerName,
                                    BigDecimal amount, BigDecimal fee, EconomyService economy) {
        return database.transaction(connection -> {
            EconomyService.Result paid = economy.debit(connection, placer, amount.add(fee));
            if (paid != EconomyService.Result.OK) {
                return new Placed(paid, null);
            }
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO hyzen_bounties (target, target_name, placer, placer_name, amount, fee) "
                            + "VALUES (?, ?, ?, ?, ?, ?)")) {
                insert.setObject(1, target);
                insert.setString(2, targetName);
                insert.setObject(3, placer);
                insert.setString(4, placerName);
                insert.setBigDecimal(5, amount);
                insert.setBigDecimal(6, fee);
                insert.executeUpdate();
            }
            return new Placed(EconomyService.Result.OK, potIn(connection, target).total());
        });
    }

    /** All or nothing; a racing second claim waits on the row locks, then matches none. */
    CompletableFuture<Claimed> claim(UUID target, UUID killer, String killerName, String killerIp, String targetIp,
                                     BountySettings settings, EconomyService economy) {
        return database.transaction(connection -> {
            try (PreparedStatement any = connection.prepareStatement(
                    "SELECT 1 FROM hyzen_bounties WHERE target = ? AND status = 'ACTIVE' LIMIT 1")) {
                any.setObject(1, target);
                try (ResultSet rows = any.executeQuery()) {
                    if (!rows.next()) {
                        return Claimed.refused(Outcome.NONE);
                    }
                }
            }
            if (settings.blockSameIp()) {
                Outcome ips = checkIps(connection, target, killer, killerIp, targetIp, settings.ipHistoryDays());
                if (ips != Outcome.OK) {
                    return Claimed.refused(ips);
                }
            }
            BigDecimal total;
            int placements;
            try (PreparedStatement claim = connection.prepareStatement(
                    "WITH claimed AS (UPDATE hyzen_bounties SET status = 'CLAIMED', ended_at = now(), "
                            + "claimed_by = ?, claimer_name = ? WHERE target = ? AND status = 'ACTIVE' RETURNING amount) "
                            + "SELECT COALESCE(SUM(amount), 0), COUNT(*) FROM claimed")) {
                claim.setObject(1, killer);
                claim.setString(2, killerName);
                claim.setObject(3, target);
                try (ResultSet rows = claim.executeQuery()) {
                    rows.next();
                    total = rows.getBigDecimal(1);
                    placements = rows.getInt(2);
                }
            }
            if (placements == 0) {
                return Claimed.refused(Outcome.NONE);
            }
            if (economy.credit(connection, killer, total) != EconomyService.Result.OK) {
                throw new SQLException("could not pay the bounty on " + target + " to " + killer);
            }
            return new Claimed(Outcome.OK, total, placements);
        });
    }

    private static Outcome checkIps(Connection connection, UUID target, UUID killer, String killerIp, String targetIp,
                                    int days) throws SQLException {
        if (killerIp != null && killerIp.equals(targetIp)) {
            return Outcome.SHARED_IP;
        }
        if (days <= 0) {
            return killerIp == null || targetIp == null ? Outcome.UNKNOWN_IP : Outcome.OK;
        }
        try (PreparedStatement shared = connection.prepareStatement(
                "SELECT EXISTS (SELECT 1 FROM hyzen_player_ips a JOIN hyzen_player_ips b ON a.ip = b.ip "
                        + "WHERE a.uuid = ? AND b.uuid = ? AND a.last_seen > now() - make_interval(days => ?) "
                        + "AND b.last_seen > now() - make_interval(days => ?)), "
                        + "EXISTS (SELECT 1 FROM hyzen_player_ips WHERE uuid = ?), "
                        + "EXISTS (SELECT 1 FROM hyzen_player_ips WHERE uuid = ?)")) {
            shared.setObject(1, killer);
            shared.setObject(2, target);
            shared.setInt(3, days);
            shared.setInt(4, days);
            shared.setObject(5, killer);
            shared.setObject(6, target);
            try (ResultSet rows = shared.executeQuery()) {
                rows.next();
                if (rows.getBoolean(1)) {
                    return Outcome.SHARED_IP;
                }
                boolean killerKnown = killerIp != null || rows.getBoolean(2);
                boolean targetKnown = targetIp != null || rows.getBoolean(3);
                return killerKnown && targetKnown ? Outcome.OK : Outcome.UNKNOWN_IP;
            }
        }
    }

    /** Staff only: ends every open bounty on the target and gives each placer back what they put in, not the fee. */
    CompletableFuture<Removed> remove(UUID target, String staff, EconomyService economy) {
        return database.transaction(connection -> {
            Map<UUID, BigDecimal> refunds = new TreeMap<>();
            int placements = 0;
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE hyzen_bounties SET status = 'REMOVED', ended_at = now(), removed_by = ? "
                            + "WHERE target = ? AND status = 'ACTIVE' RETURNING placer, amount")) {
                update.setString(1, staff);
                update.setObject(2, target);
                try (ResultSet rows = update.executeQuery()) {
                    while (rows.next()) {
                        refunds.merge(UUID.fromString(rows.getString("placer")), rows.getBigDecimal("amount"), BigDecimal::add);
                        placements++;
                    }
                }
            }
            BigDecimal total = BigDecimal.ZERO;
            // Balance rows locked in UUID order, the same rule AuctionRepository.buy keeps.
            for (Map.Entry<UUID, BigDecimal> refund : refunds.entrySet()) {
                if (economy.credit(connection, refund.getKey(), refund.getValue()) != EconomyService.Result.OK) {
                    throw new SQLException("could not refund a bounty on " + target + " to " + refund.getKey());
                }
                total = total.add(refund.getValue());
            }
            return new Removed(placements, total, new ArrayList<>(refunds.keySet()));
        });
    }

    CompletableFuture<List<Pot>> top(int limit) {
        return database.read(connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT target, (array_agg(target_name ORDER BY id DESC))[1] AS name, SUM(amount) AS total, "
                            + "COUNT(DISTINCT placer) AS placers FROM hyzen_bounties WHERE status = 'ACTIVE' "
                            + "GROUP BY target ORDER BY total DESC, target LIMIT ?")) {
                select.setInt(1, limit);
                List<Pot> out = new ArrayList<>();
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        out.add(new Pot(UUID.fromString(rows.getString("target")), rows.getString("name"),
                                rows.getBigDecimal("total"), rows.getInt("placers")));
                    }
                }
                return out;
            }
        });
    }

    CompletableFuture<Pot> pot(UUID target) {
        return database.read(connection -> potIn(connection, target));
    }

    private static Pot potIn(Connection connection, UUID target) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT COALESCE(SUM(amount), 0), COUNT(DISTINCT placer) FROM hyzen_bounties "
                        + "WHERE target = ? AND status = 'ACTIVE'")) {
            select.setObject(1, target);
            try (ResultSet rows = select.executeQuery()) {
                rows.next();
                return new Pot(target, null, rows.getBigDecimal(1), rows.getInt(2));
            }
        }
    }

    CompletableFuture<Void> recordIp(UUID player, String ip) {
        return database.transaction(connection -> {
            try (PreparedStatement upsert = connection.prepareStatement(
                    "INSERT INTO hyzen_player_ips (uuid, ip) VALUES (?, ?) "
                            + "ON CONFLICT (uuid, ip) DO UPDATE SET last_seen = now()")) {
                upsert.setObject(1, player);
                upsert.setString(2, ip);
                upsert.executeUpdate();
            }
            return null;
        });
    }

    /** Addresses older than the window can no longer block a claim, so they are not kept. */
    CompletableFuture<Integer> purgeIps(int days) {
        return database.transaction(connection -> {
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM hyzen_player_ips WHERE last_seen < now() - make_interval(days => ?)")) {
                delete.setInt(1, days);
                return delete.executeUpdate();
            }
        });
    }
}
