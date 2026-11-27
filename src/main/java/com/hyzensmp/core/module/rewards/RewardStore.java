package com.hyzensmp.core.module.rewards;

import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.storage.Database;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Every payout is a row keyed on (player, reward) inserted in the same transaction as its money. */
final class RewardStore {

    record Daily(boolean claimed, int streak, int best, LocalDate lastDay, Reward reward, boolean reset,
                 int priorStreak, int priorBest, LocalDate priorLast) { }

    record Sales(BigDecimal sold, List<RewardSettings.SaleMilestone> paid) { }

    private static final int TIMEOUT_SECONDS = 5;

    private final Database database;
    private final EconomyService economy;

    RewardStore(Database database, EconomyService economy) {
        this.database = database;
        this.economy = economy;
    }

    CompletableFuture<RewardState> load(UUID player) {
        return database.read(connection -> {
            RewardState state = new RewardState();
            try (PreparedStatement select = prepare(connection,
                    "SELECT reward FROM hyzen_reward_claims WHERE uuid = ? AND reward NOT LIKE 'daily:%'")) {
                select.setObject(1, player);
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        state.claimed.add(rows.getString(1));
                    }
                }
            }
            try (PreparedStatement select = prepare(connection,
                    "SELECT streak, best, last_day FROM hyzen_reward_streaks WHERE uuid = ?")) {
                select.setObject(1, player);
                try (ResultSet rows = select.executeQuery()) {
                    if (rows.next()) {
                        state.streak = rows.getInt(1);
                        state.best = rows.getInt(2);
                        state.lastDay = rows.getDate(3).toLocalDate();
                    }
                }
            }
            state.sold = sold(connection, player);
            state.loaded = true;
            return state;
        });
    }

    CompletableFuture<Boolean> claimOnce(UUID player, String key, Reward reward) {
        return database.transaction(connection -> insert(connection, player, key, reward));
    }

    /** On the calling thread: the starter kit is decided inside the landing event, before anything else touches the inventory. */
    boolean claimOnceNow(UUID player, String key, Reward reward) throws SQLException {
        return database.blocking(connection -> insert(connection, player, key, reward));
    }

    CompletableFuture<Daily> claimDaily(UUID player, LocalDate today, RewardSettings settings) {
        return database.transaction(connection -> {
            int streak = 0;
            int best = 0;
            LocalDate last = null;
            try (PreparedStatement select = prepare(connection,
                    "SELECT streak, best, last_day FROM hyzen_reward_streaks WHERE uuid = ? FOR UPDATE")) {
                select.setObject(1, player);
                try (ResultSet rows = select.executeQuery()) {
                    if (rows.next()) {
                        streak = rows.getInt(1);
                        best = rows.getInt(2);
                        last = rows.getDate(3).toLocalDate();
                    }
                }
            }
            if (last != null && !last.isBefore(today)) {
                return new Daily(false, streak, best, last, null, false, streak, best, last);
            }
            int next = last != null && last.equals(today.minusDays(1)) ? streak + 1 : 1;
            Reward reward = settings.dailyFor(next);
            // The first-ever claim has no streak row to lock, so this key is what stops a second pay.
            if (!insert(connection, player, "daily:" + today, reward)) {
                return new Daily(false, streak, best, last, null, false, streak, best, last);
            }
            try (PreparedStatement upsert = prepare(connection,
                    "INSERT INTO hyzen_reward_streaks (uuid, streak, best, last_day) VALUES (?, ?, ?, ?) "
                            + "ON CONFLICT (uuid) DO UPDATE SET streak = EXCLUDED.streak, "
                            + "best = GREATEST(hyzen_reward_streaks.best, EXCLUDED.streak), last_day = EXCLUDED.last_day")) {
                upsert.setObject(1, player);
                upsert.setInt(2, next);
                upsert.setInt(3, Math.max(best, next));
                upsert.setDate(4, Date.valueOf(today));
                upsert.executeUpdate();
            }
            return new Daily(true, next, Math.max(best, next), today, reward, last != null && next == 1, streak, best, last);
        });
    }

    /** Takes back a claim whose items never reached the player, so it can be claimed again. */
    CompletableFuture<Void> unclaim(UUID player, String key, Reward reward) {
        return database.transaction(connection -> {
            remove(connection, player, key, reward);
            return null;
        });
    }

    /** As {@link #unclaim}, and puts the streak back where it stood before the claim. */
    CompletableFuture<Void> unclaimDaily(UUID player, Daily daily) {
        return database.transaction(connection -> {
            remove(connection, player, "daily:" + daily.lastDay(), daily.reward());
            String sql = daily.priorLast() == null
                    ? "DELETE FROM hyzen_reward_streaks WHERE uuid = ? AND last_day = ?"
                    : "UPDATE hyzen_reward_streaks SET streak = ?, best = ?, last_day = ? WHERE uuid = ? AND last_day = ?";
            try (PreparedStatement restore = prepare(connection, sql)) {
                int i = 1;
                if (daily.priorLast() != null) {
                    restore.setInt(i++, daily.priorStreak());
                    restore.setInt(i++, daily.priorBest());
                    restore.setDate(i++, Date.valueOf(daily.priorLast()));
                }
                restore.setObject(i++, player);
                restore.setDate(i, Date.valueOf(daily.lastDay()));
                restore.executeUpdate();
            }
            return null;
        });
    }

    CompletableFuture<Sales> saleBonus(UUID player, List<RewardSettings.SaleMilestone> open) {
        return database.transaction(connection -> {
            BigDecimal sold = sold(connection, player);
            List<RewardSettings.SaleMilestone> paid = new ArrayList<>();
            for (RewardSettings.SaleMilestone milestone : open) {
                if (sold.compareTo(milestone.earned()) >= 0
                        && insert(connection, player, milestone.key(), new Reward(milestone.bonus(), Reward.NONE.items()))) {
                    paid.add(milestone);
                }
            }
            return new Sales(sold, paid);
        });
    }

    CompletableFuture<List<String>> history(UUID player, int limit) {
        return database.read(connection -> {
            List<String> out = new ArrayList<>();
            try (PreparedStatement select = prepare(connection,
                    "SELECT reward FROM hyzen_reward_claims WHERE uuid = ? ORDER BY claimed_at DESC LIMIT ?")) {
                select.setObject(1, player);
                select.setInt(2, limit);
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        out.add(rows.getString(1));
                    }
                }
            }
            return out;
        });
    }

    private boolean insert(Connection connection, UUID player, String key, Reward reward) throws SQLException {
        try (PreparedStatement insert = prepare(connection,
                "INSERT INTO hyzen_reward_claims (uuid, reward, money, items) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING")) {
            insert.setObject(1, player);
            insert.setString(2, key);
            insert.setBigDecimal(3, reward.money());
            insert.setString(4, reward.audit());
            if (insert.executeUpdate() == 0) {
                return false;
            }
        }
        if (reward.paysMoney()) {
            EconomyService.Result credited = economy.credit(connection, player, reward.money());
            if (credited != EconomyService.Result.OK) {
                throw new SQLException("credit refused: " + credited);
            }
        }
        return true;
    }

    private void remove(Connection connection, UUID player, String key, Reward reward) throws SQLException {
        try (PreparedStatement delete = prepare(connection, "DELETE FROM hyzen_reward_claims WHERE uuid = ? AND reward = ?")) {
            delete.setObject(1, player);
            delete.setString(2, key);
            if (delete.executeUpdate() == 0 || !reward.paysMoney()) {
                return;
            }
        }
        EconomyService.Result debited = economy.debit(connection, player, reward.money());
        if (debited != EconomyService.Result.OK) {
            throw new SQLException("debit refused: " + debited);
        }
    }

    private static BigDecimal sold(Connection connection, UUID player) throws SQLException {
        try (PreparedStatement select = prepare(connection,
                "SELECT COALESCE(SUM(total), 0) FROM hyzen_sell_log WHERE uuid = ?")) {
            select.setObject(1, player);
            try (ResultSet rows = select.executeQuery()) {
                rows.next();
                return rows.getBigDecimal(1);
            }
        }
    }

    private static PreparedStatement prepare(Connection connection, String sql) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        statement.setQueryTimeout(TIMEOUT_SECONDS);
        return statement;
    }
}
