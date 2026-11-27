package com.hyzensmp.core.module.moderation;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;

/** {@code /banhistory <player>}: every ban, active and lifted, newest first. */
public final class BanHistoryCommand extends HyzenCommand {

    private final ModerationModule module;

    public BanHistoryCommand(HyzenCore plugin, ModerationModule module) {
        super(plugin, ModerationModule.BAN, false);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (!module.available()) {
            plugin.messages().send(sender, "ban-unavailable");
            return;
        }
        if (args.length != 1) {
            plugin.messages().send(sender, "banhistory-usage");
            return;
        }
        module.resolve(args[0], false).thenAccept(target -> {
            if (target == null) {
                plugin.messages().send(sender, "banhistory-empty", Messages.placeholder("player", args[0]));
                return;
            }
            module.history(sender, target);
        }).exceptionally(error -> {
            plugin.messages().send(sender, "ban-failed");
            plugin.getLogger().warning("Ban history lookup for " + args[0] + " failed: " + error.getMessage());
            return null;
        });
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length != 1) {
            return List.of();
        }
        List<String> names = new ArrayList<>(module.bannedNames());
        for (Player online : plugin.getServer().getOnlinePlayers()) {
            names.add(online.getName());
        }
        return UnbanCommand.matching(names, args[0]);
    }
}
