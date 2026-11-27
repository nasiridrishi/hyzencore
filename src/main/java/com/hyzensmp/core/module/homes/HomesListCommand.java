package com.hyzensmp.core.module.homes;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.Set;

/** {@code /homes} — list the sender's homes and their limit. */
public final class HomesListCommand extends HyzenCommand {

    private final HomesModule module;

    public HomesListCommand(HyzenCore plugin, HomesModule module) {
        super(plugin, null, true);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        Player player = player(sender);
        if (!module.isLoaded(player)) {
            plugin.messages().send(player, "homes-loading");
            return;
        }
        Set<String> names = module.homes(player).keySet();
        int limit = module.limit(player);
        String limitText = limit == Integer.MAX_VALUE ? "unlimited" : String.valueOf(limit);
        if (names.isEmpty()) {
            plugin.messages().send(player, "homes-empty", Messages.placeholder("limit", limitText));
            return;
        }
        plugin.messages().send(player, "homes-list",
                Messages.placeholder("count", String.valueOf(names.size())),
                Messages.placeholder("limit", limitText),
                Messages.placeholder("homes", String.join(", ", names)));
    }
}
