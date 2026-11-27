package com.hyzensmp.core.module.homes;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/** {@code /sethome [name]} — save the current location as a home (default name "home"). */
public final class SetHomeCommand extends HyzenCommand {

    private final HomesModule module;

    public SetHomeCommand(HyzenCore plugin, HomesModule module) {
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
        if (!module.allowsHomes(player.getWorld())) {
            plugin.messages().send(player, "home-world-blocked");
            return;
        }
        String name = HomesModule.normalize(args.length >= 1 ? args[0] : "home");
        switch (module.setHome(player, name, player.getLocation())) {
            case OK -> plugin.messages().send(player, "home-set", Messages.placeholder("home", name));
            case INVALID_NAME -> plugin.messages().send(player, "home-invalid-name");
            case LIMIT_REACHED -> plugin.messages().send(player, "home-limit-reached",
                    Messages.placeholder("limit", String.valueOf(module.limit(player))));
        }
    }
}
