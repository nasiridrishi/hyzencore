package com.hyzensmp.core.storage;

import com.hyzensmp.core.HyzenCore;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * One-shot import of the file-backed {@code data/} tree into PostgreSQL, run at enable when the
 * database is empty.
 *
 * <p>Deliberately conservative, because this moves player balances. A namespace is imported only if
 * it currently holds zero rows, so a half-finished run cannot double-import, and the YAML files are
 * never deleted: they stay as the rollback path until the database has proven itself.
 *
 * <p>Runs synchronously on the enabling thread. Modules read their data as they construct, so this
 * has to finish before they do.
 */
final class YamlImport {

    private YamlImport() {
    }

    static void run(HyzenCore plugin, PostgresStorage storage) {
        Path root = plugin.getDataFolder().toPath().resolve("data");
        if (!Files.isDirectory(root)) {
            return;
        }
        List<Path> namespaces = new ArrayList<>();
        try (Stream<Path> entries = Files.list(root)) {
            entries.filter(Files::isDirectory).forEach(namespaces::add);
        } catch (Exception failed) {
            plugin.getLogger().warning("Could not scan " + root + " for import: " + failed.getMessage());
            return;
        }

        for (Path directory : namespaces) {
            String namespace = directory.getFileName().toString();
            try {
                if (storage.count(namespace) > 0) {
                    continue;
                }
            } catch (Exception failed) {
                plugin.getLogger().warning("Skipping import of '" + namespace + "': " + failed.getMessage());
                continue;
            }
            importNamespace(plugin, storage, directory, namespace);
        }
    }

    private static void importNamespace(HyzenCore plugin, PostgresStorage storage, Path directory, String namespace) {
        List<Path> documents = new ArrayList<>();
        try (Stream<Path> files = Files.list(directory)) {
            files.filter(path -> path.getFileName().toString().endsWith(".yml")).forEach(documents::add);
        } catch (Exception failed) {
            plugin.getLogger().warning("Could not list '" + namespace + "' for import: " + failed.getMessage());
            return;
        }
        if (documents.isEmpty()) {
            return;
        }

        int imported = 0;
        int failures = 0;
        for (Path document : documents) {
            String name = document.getFileName().toString();
            String id = name.substring(0, name.length() - ".yml".length());
            try {
                File file = document.toFile();
                YamlConfiguration config = new YamlConfiguration();
                config.load(file);
                storage.write(namespace, id, config.saveToString());
                imported++;
            } catch (Exception failed) {
                failures++;
                plugin.getLogger().warning("Import failed for " + namespace + "/" + id + ": " + failed.getMessage());
            }
        }
        plugin.getLogger().info("Imported " + imported + " document(s) into '" + namespace + "'"
                + (failures > 0 ? " (" + failures + " failed)" : "") + ". The YAML files are left in place.");
    }
}
