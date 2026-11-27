package com.hyzensmp.core.module.homes;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Teleports;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;

/** {@code /home [name]} — teleport to a home (default name "home"). */
public final class HomeCommand extends HyzenCommand {

    private final HomesModule module;

    public HomeCommand(HyzenCore plugin, HomesModule module) {
        super(plugin, null, true);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        Player player = player(sender);
        // Not left to combat's blocked-commands list: that matches on the typed word, so /hyzencore:home
        // walks straight past it.
        if (!plugin.canTeleport(player)) {
            plugin.messages().send(player, "cannot-teleport-now");
            return;
        }
        if (!module.isLoaded(player)) {
            plugin.messages().send(player, "homes-loading");
            return;
        }
        String name = HomesModule.normalize(args.length >= 1 ? args[0] : "home");
        Location home = module.home(player, name);
        if (home == null) {
            String available = String.join(", ", module.homes(player).keySet());
            plugin.messages().send(player, "home-unknown",
                    Messages.placeholder("home", name),
                    Messages.placeholder("homes", available.isEmpty() ? "none" : available));
            return;
        }
        Teleports.thenOnEntity(player, plugin, Teleports.to(player, home), success ->
                plugin.messages().send(player, success ? "home-teleported" : "teleport-failed",
                        Messages.placeholder("home", name)));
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
