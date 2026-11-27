package com.hyzensmp.core.module.coins;

import com.hyzensmp.core.HyzenCore;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.jspecify.annotations.NonNull;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** {@code %hyzencoins_...%}. Only referenced once PlaceholderAPI is known to be loaded. */
final class CoinsExpansion extends PlaceholderExpansion {

    private final HyzenCore plugin;
    private final CoinsModule coins;

    private CoinsExpansion(HyzenCore plugin, CoinsModule coins) {
        this.plugin = plugin;
        this.coins = coins;
    }

    static Runnable register(HyzenCore plugin, CoinsModule coins) {
        CoinsExpansion expansion = new CoinsExpansion(plugin, coins);
        if (!expansion.register()) {
            plugin.getLogger().warning("Coins: PlaceholderAPI refused the hyzencoins placeholders.");
            return () -> { };
        }
        return expansion::unregister;
    }

    @Override
    public @NonNull String getIdentifier() {
        return "hyzencoins";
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
        String[] parts = params.toLowerCase().split("_");
        if (parts[0].equals("top") && parts.length == 3) {
            return top(parts[1], parts[2]);
        }
        if (player == null) {
            return "";
        }
        return switch (params.toLowerCase()) {
            case "balance" -> coins.format(coins.balance(player.getUniqueId()));
            case "balance_raw" -> String.valueOf(coins.balance(player.getUniqueId()));
            case "tier" -> tier(player);
            case "next" -> {
                long seconds = coins.earnings() == null ? -1 : coins.earnings().secondsToNext(player.getUniqueId(), coins.settings());
                yield seconds < 0 ? "-" : Earnings.duration(seconds);
            }
            default -> null;
        };
    }

    private String tier(OfflinePlayer player) {
        Activity state = coins.earnings() == null ? null : coins.earnings().state(player.getUniqueId());
        return state == null ? "-" : PlainTextComponentSerializer.plainText()
                .serialize(plugin.messages().render(Earnings.tierKey(state.tier)));
    }

    private String top(String rawRank, String field) {
        int rank;
        try {
            rank = Integer.parseInt(rawRank);
        } catch (NumberFormatException notARank) {
            return null;
        }
        if (rank < 1 || rank > 100) {
            return null;
        }
        List<Map.Entry<UUID, Long>> top = coins.top(rank);
        Map.Entry<UUID, Long> entry = top.size() >= rank ? top.get(rank - 1) : null;
        return switch (field) {
            case "name" -> {
                String name = entry == null ? null : Bukkit.getOfflinePlayer(entry.getKey()).getName();
                yield entry == null ? "-" : name == null ? "Unknown" : name;
            }
            case "value" -> entry == null ? "-" : coins.format(entry.getValue());
            case "raw" -> entry == null ? "0" : String.valueOf(entry.getValue());
            default -> null;
        };
    }
}
