package com.hyzensmp.core.storage;

import org.bukkit.configuration.file.YamlConfiguration;

import java.util.concurrent.CompletableFuture;

/**
 * Persistence abstraction. Feature code never touches files or a database directly, so the
 * file-backed launch implementation can be swapped for MySQL post-launch with no feature changes.
 *
 * <p>Data is addressed by {@code namespace} (e.g. "homes", "spawn", "economy") and {@code id}
 * (usually a player UUID string, or a fixed key like "server" for global data). Each document is
 * a {@link YamlConfiguration}, which serialises Bukkit types such as {@code Location} directly.
 *
 * <p>All methods are non-blocking: I/O runs on the async scheduler and completes the returned
 * future. Callers that need to touch world state again must hop back onto the correct region/entity
 * scheduler themselves.
 */
public interface Storage {

    /** Whether a document exists. Cheap (a filesystem check); safe to call off the main thread. */
    boolean exists(String namespace, String id);

    /** Load a document, or an empty configuration if it does not exist. Never returns null. */
    CompletableFuture<YamlConfiguration> load(String namespace, String id);

    /** Persist a document atomically (temp file + rename), creating directories as needed. */
    CompletableFuture<Void> save(String namespace, String id, YamlConfiguration data);

    /**
     * All document ids in a namespace (e.g. every player with an economy balance). Used by scans
     * like {@code /baltop}. A filesystem/DB listing; call it off the main thread.
     */
    java.util.Set<String> listIds(String namespace);

    /** Flush and release any resources. */
    CompletableFuture<Void> close();
}
