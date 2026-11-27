package com.hyzensmp.core.module.anticheat;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/** {@code /sus}, {@code /sus <player>}, {@code /sus clear <player>}. The console gets text instead of menus. */
final class SusCommand extends HyzenCommand {

    private static final int CONSOLE_LIST = 10;

    private final AnticheatModule module;

    SusCommand(HyzenCore plugin, AnticheatModule module) {
        super(plugin, "hyzen.staff.sus", false);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (args.length == 0) {
            if (sender instanceof Player player) {
                new SusMenu(plugin, module, player).open();
            } else {
                list(sender);
            }
            return;
        }
        if (args[0].equalsIgnoreCase("clear")) {
            if (!sender.hasPermission(AnticheatModule.MANAGE)) {
                plugin.messages().send(sender, "no-permission");
                return;
            }
            if (args.length != 2) {
                plugin.messages().send(sender, "sus-usage");
                return;
            }
            FlagLog.Suspect suspect = module.log().find(args[1]);
            if (suspect == null) {
                plugin.messages().send(sender, "sus-unknown", Messages.placeholder("player", args[1]));
                return;
            }
            SusMenu.clear(plugin, module, sender, suspect.uuid(), suspect.name());
            return;
        }
        if (args.length != 1) {
            plugin.messages().send(sender, "sus-usage");
            return;
        }
        FlagLog.Suspect suspect = module.log().find(args[0]);
        if (suspect == null) {
            plugin.messages().send(sender, "sus-unknown", Messages.placeholder("player", args[0]));
            return;
        }
        if (sender instanceof Player player) {
            new SusMenu(plugin, module, player).openPlayer(suspect.uuid());
        } else {
            summary(sender, suspect);
        }
    }

    private void list(CommandSender sender) {
        List<FlagLog.Suspect> suspects = new ArrayList<>(module.log().suspects());
        if (suspects.isEmpty()) {
            plugin.messages().send(sender, "sus-empty");
            return;
        }
        suspects.sort(Comparator.comparing(FlagLog.Suspect::lastAt).reversed());
        suspects.stream().limit(CONSOLE_LIST).forEach(suspect -> summary(sender, suspect));
    }

    private void summary(CommandSender sender, FlagLog.Suspect suspect) {
        String checks = suspect.checks().stream().limit(5)
                .map(entry -> entry.getKey() + " x" + entry.getValue()).collect(Collectors.joining(", "));
        plugin.messages().send(sender, "sus-line",
                Messages.placeholder("player", suspect.name()),
                Messages.placeholder("status", Bukkit.getPlayer(suspect.uuid()) != null ? "online" : "offline"),
                Messages.placeholder("count", String.valueOf(suspect.total())),
                Messages.placeholder("ago", SusMenu.ago(suspect.lastAt())),
                Messages.placeholder("checks", checks));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 0 || args.length > 2 || (args.length == 2 && !args[0].equalsIgnoreCase("clear"))) {
            return List.of();
        }
        String prefix = args[args.length - 1].toLowerCase();
        List<String> out = new ArrayList<>();
        if (args.length == 1 && "clear".startsWith(prefix) && sender.hasPermission(AnticheatModule.MANAGE)) {
            out.add("clear");
        }
        for (FlagLog.Suspect suspect : module.log().suspects()) {
            if (suspect.name() != null && suspect.name().toLowerCase().startsWith(prefix)) {
                out.add(suspect.name());
            }
        }
        return out;
    }
}
