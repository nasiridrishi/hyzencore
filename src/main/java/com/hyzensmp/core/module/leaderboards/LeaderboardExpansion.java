package com.hyzensmp.core.module.leaderboards;

import com.hyzensmp.core.HyzenCore;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;
import org.jspecify.annotations.NonNull;

/** Only referenced once PlaceholderAPI is known to be loaded, so its absence never breaks class loading. */
final class LeaderboardExpansion extends PlaceholderExpansion {

    private final HyzenCore plugin;
    private final LeaderboardsModule module;

    private LeaderboardExpansion(HyzenCore plugin, LeaderboardsModule module) {
        this.plugin = plugin;
        this.module = module;
    }

    static Runnable register(HyzenCore plugin, LeaderboardsModule module) {
        LeaderboardExpansion expansion = new LeaderboardExpansion(plugin, module);
        if (!expansion.register()) {
            plugin.getLogger().warning("Leaderboards: PlaceholderAPI refused the hyzenlb placeholders.");
            return () -> { };
        }
        return expansion::unregister;
    }

    @Override
    public @NonNull String getIdentifier() {
        return "hyzenlb";
    }

    @Override
    public @NonNull String getAuthor() {
        return "Nasir";
    }

    @Override
    public @NonNull String getVersion() {
        return plugin.getPluginMeta().getVersion();
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public String onRequest(OfflinePlayer player, @NonNull String params) {
        String[] parts = params.split("_");
        if (parts.length == 2 && parts[1].equalsIgnoreCase("resets")) {
            Period period = Period.of(parts[0]);
            if (period == null) {
                return null;
            }
            String in = module.resetsIn(period);
            return in == null ? "never" : in;
        }
        if (parts.length < 3) {
            return null;
        }
        Category category = Category.of(parts[0]);
        Period period = Period.of(parts[1]);
        if (category == null || period == null) {
            return null;
        }
        Boards.Board board = module.boards().get(category, period);
        if (parts.length == 3) {
            if (player == null) {
                return "";
            }
            int rank = board.rankOf(player.getUniqueId());
            return field(category, rank == 0 ? null : board.at(rank), parts[2], rank);
        }
        if (parts.length != 4) {
            return null;
        }
        int rank;
        try {
            rank = Integer.parseInt(parts[2]);
        } catch (NumberFormatException notARank) {
            return null;
        }
        return field(category, board.at(rank), parts[3], rank);
    }

    private String field(Category category, Boards.Entry entry, String field, int rank) {
        return switch (field.toLowerCase()) {
            case "name" -> entry == null ? "-" : module.name(entry);
            case "value" -> entry == null ? "-" : module.format(category, entry.value());
            case "raw" -> entry == null ? "0" : entry.value().stripTrailingZeros().toPlainString();
            case "rank" -> entry == null ? "-" : String.valueOf(rank);
            default -> null;
        };
    }
}
