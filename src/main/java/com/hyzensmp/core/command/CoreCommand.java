package com.hyzensmp.core.command;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.monitor.MonitorModule;
import com.hyzensmp.core.util.Messages;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

/** {@code /hyzencore} admin command: version/module info, config reload, and the restart countdown. */
public final class CoreCommand extends HyzenCommand {

    public CoreCommand(HyzenCore plugin) {
        super(plugin, "hyzen.admin", false);
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (args.length >= 1 && args[0].equalsIgnoreCase("reload")) {
            plugin.reloadConfig();
            plugin.messages().reload();
            plugin.cooldowns().reload();
            plugin.messages().send(sender, "reloaded");
            return;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("broadcast-restart")) {
            if (plugin.modules().get("monitor") instanceof MonitorModule monitor) {
                monitor.restarts().handle(sender, Arrays.copyOfRange(args, 1, args.length));
            } else {
                plugin.messages().send(sender, "restart-monitor-off");
            }
            return;
        }
        plugin.messages().send(sender, "info",
                Messages.placeholder("version", plugin.getPluginMeta().getVersion()),
                Messages.placeholder("modules", String.join(", ", plugin.modules().enabledIds())));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            return Stream.of("reload", "info", "broadcast-restart")
                    .filter(s -> s.startsWith(args[0].toLowerCase()))
                    .toList();
        }
        return List.of();
    }
}
