package com.hyzensmp.core.module.homes;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;

/** {@code /delhome <name>} — remove a home. */
public final class DelHomeCommand extends HyzenCommand {

    private final HomesModule module;

    public DelHomeCommand(HyzenCore plugin, HomesModule module) {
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
        if (args.length < 1) {
            plugin.messages().send(player, "delhome-usage");
            return;
        }
        String name = HomesModule.normalize(args[0]);
        if (module.deleteHome(player, name)) {
            plugin.messages().send(player, "home-deleted", Messages.placeholder("home", name));
        } else {
            plugin.messages().send(player, "home-unknown",
                    Messages.placeholder("home", name),
                    Messages.placeholder("homes", homesOrNone(player)));
        }
    }

    private String homesOrNone(Player player) {
        String joined = String.join(", ", module.homes(player).keySet());
        return joined.isEmpty() ? "none" : joined;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1 && sender instanceof Player player && module.isLoaded(player)) {
            List<String> out = new ArrayList<>();
            String prefix = args[0].toLowerCase();
            for (String name : module.homes(player).keySet()) {
                if (name.startsWith(prefix)) {
                    out.add(name);
                }
            }
            return out;
        }
        return List.of();
    }
}
