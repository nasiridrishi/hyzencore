package com.hyzensmp.core.module.anticheat;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;

/** {@code /totempop <player>}: pops their totem, times the re-equip, gives the totem back. */
final class TotemPopCommand extends HyzenCommand {

    private final AnticheatModule module;

    TotemPopCommand(HyzenCore plugin, AnticheatModule module) {
        super(plugin, "hyzen.staff.totempop", false);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (args.length != 1) {
            plugin.messages().send(sender, "totempop-usage");
            return;
        }
        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null) {
            plugin.messages().send(sender, "player-not-found", Messages.placeholder("player", args[0]));
            return;
        }
        Schedulers.entity(plugin, target, () -> module.totems().test(sender, target),
                () -> plugin.messages().send(sender, "player-not-found", Messages.placeholder("player", args[0])));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length != 1) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        String prefix = args[0].toLowerCase();
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (online.getName().toLowerCase().startsWith(prefix)) {
                out.add(online.getName());
            }
        }
        return out;
    }
}
