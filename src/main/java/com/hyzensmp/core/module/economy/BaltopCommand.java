package com.hyzensmp.core.module.economy;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.module.leaderboards.LeaderboardsModule;
import com.hyzensmp.core.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** {@code /baltop} — the richest players. Reads the in-memory balance cache (no I/O). */
public final class BaltopCommand extends HyzenCommand {

    private static final int TOP_N = 10;

    private final EconomyService economy;

    public BaltopCommand(HyzenCore plugin, EconomyService economy) {
        super(plugin, null, false);
        this.economy = economy;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        LeaderboardsModule boards = plugin.modules().get("leaderboards") instanceof LeaderboardsModule module ? module : null;
        List<Map.Entry<UUID, BigDecimal>> top = boards == null ? economy.top(TOP_N)
                : economy.top(Integer.MAX_VALUE).stream().filter(entry -> !boards.hidden(entry.getKey())).limit(TOP_N).toList();
        if (top.isEmpty()) {
            plugin.messages().send(sender, "baltop-empty");
            return;
        }
        plugin.messages().send(sender, "baltop-header");
        int rank = 1;
        for (Map.Entry<UUID, BigDecimal> entry : top) {
            String name = Bukkit.getOfflinePlayer(entry.getKey()).getName();
            plugin.messages().send(sender, "baltop-line",
                    Messages.placeholder("rank", String.valueOf(rank++)),
                    Messages.placeholder("player", name == null ? "unknown" : name),
                    Messages.placeholder("amount", economy.format(entry.getValue())));
        }
        if (boards != null) {
            plugin.messages().send(sender, "baltop-more");
        }
    }
}
