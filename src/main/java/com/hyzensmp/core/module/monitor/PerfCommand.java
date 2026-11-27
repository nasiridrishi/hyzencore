package com.hyzensmp.core.module.monitor;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;

import java.util.List;

/** {@code /perf} (alias {@code /lag}): tick health for staff. {@code /perf lagtest} is an admin test hook. */
public final class PerfCommand extends HyzenCommand {

    private static final String ADMIN = "hyzen.admin";

    private final MonitorModule module;

    public PerfCommand(HyzenCore plugin, MonitorModule module) {
        super(plugin, MonitorModule.PERF, false);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (args.length >= 1 && args[0].equalsIgnoreCase("lagtest") && sender.hasPermission(ADMIN)) {
            lagTest(sender, args);
            return;
        }
        double[] tps = plugin.getServer().getTPS();
        plugin.messages().send(sender, "perf-header");
        plugin.messages().send(sender, "perf-tps",
                tps("now", module.recentTps(5)), tps("1m", tps[0]), tps("5m", tps[1]), tps("15m", tps[2]));
        plugin.messages().send(sender, "perf-mspt",
                mspt("avg", module.averageMspt()), mspt("peak", module.peakMspt()), mspt("peak-1m", module.recentPeakMspt(60)));
        int chunks = 0;
        int entities = 0;
        for (World world : plugin.getServer().getWorlds()) {
            int worldChunks = world.getChunkCount();
            int worldEntities = world.getEntityCount();
            chunks += worldChunks;
            entities += worldEntities;
            plugin.messages().send(sender, "perf-world",
                    Messages.placeholder("world", world.getName()),
                    Messages.placeholder("chunks", String.valueOf(worldChunks)),
                    Messages.placeholder("entities", String.valueOf(worldEntities)),
                    Messages.placeholder("players", String.valueOf(world.getPlayerCount())));
        }
        plugin.messages().send(sender, "perf-totals",
                Messages.placeholder("chunks", String.valueOf(chunks)),
                Messages.placeholder("entities", String.valueOf(entities)),
                Messages.placeholder("players", String.valueOf(plugin.getServer().getOnlinePlayers().size())));
    }

    private void lagTest(CommandSender sender, String[] args) {
        if (args.length == 2 && args[1].equalsIgnoreCase("stop")) {
            plugin.messages().send(sender, module.stopLagTest() ? "perf-lagtest-stopped" : "perf-lagtest-none");
            return;
        }
        if (!module.lagTestAllowed()) {
            plugin.messages().send(sender, "perf-lagtest-off");
            return;
        }
        Integer mspt = args.length == 3 ? parse(args[1]) : null;
        Integer seconds = args.length == 3 ? parse(args[2]) : null;
        if (mspt == null || seconds == null || mspt < 1 || seconds < 1
                || mspt > MonitorModule.lagTestMaxMspt() || seconds > MonitorModule.lagTestMaxSeconds()) {
            plugin.messages().send(sender, "perf-lagtest-usage",
                    Messages.placeholder("max-mspt", String.valueOf(MonitorModule.lagTestMaxMspt())),
                    Messages.placeholder("max-seconds", String.valueOf(MonitorModule.lagTestMaxSeconds())));
            return;
        }
        module.startLagTest(mspt, seconds);
        plugin.messages().send(sender, "perf-lagtest-started",
                Messages.placeholder("mspt", String.valueOf(mspt)), Messages.placeholder("seconds", String.valueOf(seconds)));
    }

    private static Integer parse(String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException notNumber) {
            return null;
        }
    }

    private static TagResolver tps(String name, double value) {
        String colour = value >= 19.0 ? "green" : value >= 15.0 ? "yellow" : "red";
        return Placeholder.parsed("tps-" + name, "<" + colour + ">" + MonitorModule.format(value) + "</" + colour + ">");
    }

    private static TagResolver mspt(String name, double value) {
        String colour = value < 40.0 ? "green" : value < 50.0 ? "yellow" : "red";
        return Placeholder.parsed("mspt-" + name, "<" + colour + ">" + MonitorModule.format(value) + "</" + colour + ">");
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1 && sender.hasPermission(ADMIN) && "lagtest".startsWith(args[0].toLowerCase())) {
            return List.of("lagtest");
        }
        if (args.length == 2 && sender.hasPermission(ADMIN) && args[0].equalsIgnoreCase("lagtest")) {
            return List.of("stop");
        }
        return List.of();
    }
}
