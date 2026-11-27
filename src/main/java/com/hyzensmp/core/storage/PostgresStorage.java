package com.hyzensmp.core.storage;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;

/**
 * PostgreSQL-backed {@link Storage}: the same YAML documents as {@link FileStorage}, stored one row
 * per {@code (namespace, id)} instead of one file. Feature modules see no difference, which is the
 * point; only the durability and the multi-instance story change.
 */
public final class PostgresStorage implements Storage {

    private final HyzenCore plugin;
    private final PostgresDatabase database;

    public PostgresStorage(HyzenCore plugin, PostgresDatabase database) {
        this.plugin = plugin;
        this.database = database;
    }

    /** Import the file-backed {@code data/} tree, for namespaces the database does not already hold. */
    public void importFromFiles() {
        YamlImport.run(plugin, this);
    }

    @Override
    public boolean exists(String namespace, String id) {
        try (Connection connection = database.borrow();
             PreparedStatement select = connection.prepareStatement(
                     "SELECT 1 FROM documents WHERE namespace = ? AND id = ?")) {
            select.setString(1, namespace);
            select.setString(2, id);
            try (ResultSet rows = select.executeQuery()) {
                return rows.next();
            }
        } catch (SQLException failed) {
            plugin.getLogger().warning("Could not check " + namespace + "/" + id + ": " + failed.getMessage());
            return false;
        }
    }

    @Override
    public Set<String> listIds(String namespace) {
        Set<String> ids = new TreeSet<>();
        try (Connection connection = database.borrow();
             PreparedStatement select = connection.prepareStatement(
                     "SELECT id FROM documents WHERE namespace = ?")) {
            select.setString(1, namespace);
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    ids.add(rows.getString(1));
                }
            }
        } catch (SQLException failed) {
            plugin.getLogger().warning("Could not list ids in namespace '" + namespace + "': " + failed.getMessage());
        }
        return ids;
    }

    @Override
    public CompletableFuture<YamlConfiguration> load(String namespace, String id) {
        CompletableFuture<YamlConfiguration> future = new CompletableFuture<>();
        Schedulers.async(plugin, () -> {
            try (Connection connection = database.borrow();
                 PreparedStatement select = connection.prepareStatement(
                         "SELECT data FROM documents WHERE namespace = ? AND id = ?")) {
                select.setString(1, namespace);
                select.setString(2, id);
                YamlConfiguration config = new YamlConfiguration();
                try (ResultSet rows = select.executeQuery()) {
                    if (rows.next()) {
                        config.loadFromString(rows.getString(1));
                    }
                }
                future.complete(config);
            } catch (SQLException | InvalidConfigurationException failed) {
                future.completeExceptionally(failed);
            }
        });
        return future;
    }

    @Override
    public CompletableFuture<Void> save(String namespace, String id, YamlConfiguration data) {
        String serialised = data.saveToString();
        CompletableFuture<Void> future = new CompletableFuture<>();
        Schedulers.async(plugin, () -> {
            try {
                write(namespace, id, serialised);
                future.complete(null);
            } catch (SQLException failed) {
                future.completeExceptionally(failed);
            }
        });
        return future;
    }

    /** Blocking upsert. {@link #save} wraps this; the YAML import calls it directly at enable. */
    void write(String namespace, String id, String serialised) throws SQLException {
        try (Connection connection = database.borrow();
             PreparedStatement upsert = connection.prepareStatement(
                     "INSERT INTO documents (namespace, id, data) VALUES (?, ?, ?) "
                             + "ON CONFLICT (namespace, id) DO UPDATE SET data = EXCLUDED.data, updated_at = now()")) {
            upsert.setString(1, namespace);
            upsert.setString(2, id);
            upsert.setString(3, serialised);
            upsert.executeUpdate();
        }
    }

    /** How many documents a namespace holds. Used to decide whether an import has already run. */
    int count(String namespace) throws SQLException {
        try (Connection connection = database.borrow();
             PreparedStatement select = connection.prepareStatement(
                     "SELECT count(*) FROM documents WHERE namespace = ?")) {
            select.setString(1, namespace);
            try (ResultSet rows = select.executeQuery()) {
                return rows.next() ? rows.getInt(1) : 0;
            }
        }
    }

    @Override
    public CompletableFuture<Void> close() {
        return CompletableFuture.completedFuture(null);
    }
}
