package com.hyzensmp.core.storage;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

/**
 * File-backed {@link Storage}: one YAML document per {@code namespace/id} under
 * {@code plugins/HyzenCore/data/}. Writes are atomic (write to a {@code .tmp} sibling, then rename)
 * so a crash mid-save can never truncate a player's data. All I/O runs on the async scheduler.
 */
public final class FileStorage implements Storage {

    private final HyzenCore plugin;
    private final Path root;

    public FileStorage(HyzenCore plugin) {
        this.plugin = plugin;
        this.root = plugin.getDataFolder().toPath().resolve("data");
    }

    private Path file(String namespace, String id) {
        return root.resolve(namespace).resolve(id + ".yml");
    }

    @Override
    public boolean exists(String namespace, String id) {
        return Files.exists(file(namespace, id));
    }

    @Override
    public Set<String> listIds(String namespace) {
        Path dir = root.resolve(namespace);
        Set<String> ids = new TreeSet<>();
        if (!Files.isDirectory(dir)) {
            return ids;
        }
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(p -> p.getFileName().toString().endsWith(".yml"))
                    .forEach(p -> {
                        String name = p.getFileName().toString();
                        ids.add(name.substring(0, name.length() - ".yml".length()));
                    });
        } catch (Exception e) {
            plugin.getLogger().warning("Could not list ids in namespace '" + namespace + "': " + e.getMessage());
        }
        return ids;
    }

    @Override
    public CompletableFuture<YamlConfiguration> load(String namespace, String id) {
        CompletableFuture<YamlConfiguration> future = new CompletableFuture<>();
        Schedulers.async(plugin, () -> {
            try {
                File f = file(namespace, id).toFile();
                YamlConfiguration config = new YamlConfiguration();
                if (f.exists()) {
                    config.load(f);
                }
                future.complete(config);
            } catch (Exception e) {
                future.completeExceptionally(e);
            }
        });
        return future;
    }

    @Override
    public CompletableFuture<Void> save(String namespace, String id, YamlConfiguration data) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        Schedulers.async(plugin, () -> {
            try {
                Path target = file(namespace, id);
                Files.createDirectories(target.getParent());
                Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
                data.save(tmp.toFile());
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException noAtomic) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                future.complete(null);
            } catch (Exception e) {
                future.completeExceptionally(e);
            }
        });
        return future;
    }

    @Override
    public CompletableFuture<Void> close() {
        return CompletableFuture.completedFuture(null);
    }
}
