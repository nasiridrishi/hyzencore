package com.hyzensmp.core.module.leaderboards;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

/** Reads vanilla's per-player stats JSON. Off the server thread only: it is a directory of files. */
final class StatsFiles {

    private static final List<String> KEYS = List.of("minecraft:player_kills", "minecraft:mob_kills", "minecraft:play_time");

    private StatsFiles() {
    }

    /** 26.1 keeps them in {@code <world>/players/stats}; older layouts used {@code <world>/stats}. */
    static Path locate(Path worldFolder) {
        Path dir = worldFolder;
        for (int up = 0; up < 4 && dir != null; up++, dir = dir.getParent()) {
            for (Path candidate : List.of(dir.resolve("players").resolve("stats"), dir.resolve("stats"))) {
                if (Files.isDirectory(candidate)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    /** Values follow {@link Category#STATS}. Unreadable files are skipped, not fatal. */
    static Map<UUID, long[]> read(Path dir, Logger log) {
        Map<UUID, long[]> out = new HashMap<>();
        if (dir == null) {
            return out;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, "*.json")) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                UUID uuid;
                try {
                    uuid = UUID.fromString(name.substring(0, name.length() - ".json".length()));
                } catch (IllegalArgumentException notAPlayer) {
                    continue;
                }
                try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    out.put(uuid, values(JsonParser.parseReader(reader)));
                } catch (Exception unreadable) {
                    log.warning("Leaderboards: skipped unreadable stats file " + name + ": " + unreadable.getMessage());
                }
            }
        } catch (IOException failed) {
            log.warning("Leaderboards: could not list " + dir + ": " + failed.getMessage());
        }
        return out;
    }

    private static long[] values(JsonElement root) {
        long[] values = new long[KEYS.size()];
        JsonObject stats = root.isJsonObject() ? root.getAsJsonObject().getAsJsonObject("stats") : null;
        JsonObject custom = stats == null ? null : stats.getAsJsonObject("minecraft:custom");
        if (custom == null) {
            return values;
        }
        for (int i = 0; i < KEYS.size(); i++) {
            JsonElement value = custom.get(KEYS.get(i));
            values[i] = value != null && value.isJsonPrimitive() ? value.getAsLong() : 0L;
        }
        return values;
    }
}
