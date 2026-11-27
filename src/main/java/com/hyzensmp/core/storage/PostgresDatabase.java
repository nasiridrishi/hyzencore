package com.hyzensmp.core.storage;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Schedulers;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * PostgreSQL-backed {@link Database}, pooled with HikariCP. Both the driver and the pool are
 * declared in {@code plugin.yml} under {@code libraries:} and fetched by Paper's library loader,
 * so neither is shaded into the jar.
 *
 * <p>Migrations are applied at construction, in one transaction, tracked in
 * {@code hyzen_schema_version}. Construction is deliberately synchronous and fails loudly: a server
 * that cannot reach its database should not reach the point of serving players.
 */
public final class PostgresDatabase implements Database {

    private static final List<String> MIGRATIONS =
            List.of("001-documents.sql", "002-auction.sql", "003-balances.sql", "004-auction-log.sql",
                    "005-admin-removal.sql", "006-claim-delay.sql", "007-claim-delivered.sql",
                    "008-seller-sales.sql", "009-seller-notified.sql", "010-player-settings.sql",
                    "011-auction-retention.sql", "012-bans.sql", "013-anticheat.sql",
                    "014-sell-log.sql", "015-rewards.sql", "016-leaderboards.sql",
                    "017-chat-filter.sql", "018-coins.sql", "019-auction-search.sql",
                    "020-buy-orders.sql", "021-bounties.sql", "022-social.sql", "023-crates.sql");


    private final HyzenCore plugin;
    private final HikariDataSource pool;

    public PostgresDatabase(HyzenCore plugin, DatabaseSettings settings) throws SQLException {
        this.plugin = plugin;

        // DriverManager cannot see a driver loaded by a plugin classloader, so name it explicitly
        // and force its static registration first.
        try {
            Class.forName("org.postgresql.Driver");
        } catch (ClassNotFoundException missing) {
            throw new SQLException("PostgreSQL driver missing; check the libraries: block in plugin.yml", missing);
        }

        HikariConfig config = new HikariConfig();
        config.setDriverClassName("org.postgresql.Driver");
        config.setJdbcUrl(settings.jdbcUrl());
        config.setUsername(settings.user());
        config.setPassword(settings.password());
        config.setMaximumPoolSize(settings.poolSize());
        config.setMinimumIdle(1);
        config.setPoolName("HyzenCore");
        config.setConnectionTimeout(10_000L);
        config.setInitializationFailTimeout(10_000L);
        this.pool = new HikariDataSource(config);

        migrate();
    }

    /** Borrow a pooled connection. Blocks; never call from a region thread. Caller closes it. */
    Connection borrow() throws SQLException {
        return pool.getConnection();
    }

    @Override
    public <T> CompletableFuture<T> read(SqlFunction<Connection, T> work) {
        return run(work, false);
    }

    @Override
    public <T> CompletableFuture<T> transaction(SqlFunction<Connection, T> work) {
        return run(work, true);
    }

    @Override
    public <T> T blocking(SqlFunction<Connection, T> work) throws SQLException {
        try (Connection connection = pool.getConnection()) {
            connection.setAutoCommit(false);
            try {
                T result = work.apply(connection);
                connection.commit();
                return result;
            } catch (Exception failed) {
                connection.rollback();
                throw failed instanceof SQLException sql ? sql : new SQLException(failed);
            } finally {
                connection.setAutoCommit(true);
            }
        }
    }

    private <T> CompletableFuture<T> run(SqlFunction<Connection, T> work, boolean transactional) {
        CompletableFuture<T> future = new CompletableFuture<>();
        Schedulers.async(plugin, () -> {
            try (Connection connection = pool.getConnection()) {
                if (!transactional) {
                    future.complete(work.apply(connection));
                    return;
                }
                connection.setAutoCommit(false);
                try {
                    T result = work.apply(connection);
                    connection.commit();
                    future.complete(result);
                } catch (Exception failed) {
                    connection.rollback();
                    throw failed;
                } finally {
                    connection.setAutoCommit(true);
                }
            } catch (Exception failed) {
                future.completeExceptionally(failed);
            }
        });
        return future;
    }

    @Override
    public CompletableFuture<Void> close() {
        pool.close();
        return CompletableFuture.completedFuture(null);
    }

    private void migrate() throws SQLException {
        try (Connection connection = pool.getConnection()) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE IF NOT EXISTS hyzen_schema_version ("
                        + "version TEXT PRIMARY KEY, applied_at TIMESTAMPTZ NOT NULL DEFAULT now())");
            }
            for (String migration : MIGRATIONS) {
                if (applied(connection, migration)) {
                    continue;
                }
                try (Statement statement = connection.createStatement()) {
                    statement.execute(source(migration));
                }
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO hyzen_schema_version (version) VALUES (?)")) {
                    insert.setString(1, migration);
                    insert.executeUpdate();
                }
                plugin.getLogger().info("Applied schema migration " + migration);
            }
            connection.commit();
            connection.setAutoCommit(true);
        }
    }

    private static boolean applied(Connection connection, String migration) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT 1 FROM hyzen_schema_version WHERE version = ?")) {
            select.setString(1, migration);
            try (ResultSet rows = select.executeQuery()) {
                return rows.next();
            }
        }
    }

    private String source(String migration) {
        try (InputStream in = plugin.getResource("schema/" + migration)) {
            if (in == null) {
                throw new IllegalStateException("Missing schema resource: schema/" + migration);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }
}
