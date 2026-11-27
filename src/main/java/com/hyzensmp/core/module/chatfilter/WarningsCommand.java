package com.hyzensmp.core.module.chatfilter;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;

import java.util.List;

/** {@code /warnings <player>}: live warning count, the latest warnings and the latest mutes. */
public final class WarningsCommand extends HyzenCommand {

    private final ChatFilterModule module;

    public WarningsCommand(HyzenCore plugin, ChatFilterModule module) {
        super(plugin, ChatFilterModule.WARNINGS, false);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (!module.available()) {
            plugin.messages().send(sender, "mute-unavailable");
            return;
        }
        if (args.length != 1) {
            plugin.messages().send(sender, "warnings-usage");
            return;
        }
        module.resolve(args[0]).thenAccept(target -> {
            if (target == null) {
                plugin.messages().send(sender, "warnings-none", Messages.placeholder("player", args[0]));
                return;
            }
            module.record(sender, target);
        }).exceptionally(error -> {
            plugin.messages().send(sender, "mute-failed");
            plugin.getLogger().warning("Warnings lookup for " + args[0] + " failed: " + error.getMessage());
            return null;
        });
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return getTabString(sender, args);
    }
}
