package com.hyzensmp.core.module.tpa;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.List;

/** {@code /tpa <player>} — ask to teleport to a player. */
public final class TpaCommand extends HyzenCommand {

    private final TpaModule module;

    public TpaCommand(HyzenCore plugin, TpaModule module) {
        super(plugin, null, true);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        Player player = player(sender);
        if (args.length < 1) {
            plugin.messages().send(player, "tpa-usage");
            return;
        }
        Player target = visiblePlayer(sender, args[0]);
        if (target == null || !target.isOnline()) {
            plugin.messages().send(player, "player-not-found", Messages.placeholder("player", args[0]));
            return;
        }
        if (target.equals(player)) {
            plugin.messages().send(player, "tpa-self");
            return;
        }
        if (!module.isAccepting(target.getUniqueId(), TpaRequest.Type.TO)) {
            plugin.messages().send(player, "tpa-target-not-accepting", Messages.placeholder("player", target.getName()));
            return;
        }
        module.createRequest(player, target, TpaRequest.Type.TO);
        plugin.messages().send(player, "tpa-sent", Messages.placeholder("player", target.getName()));
        plugin.messages().send(target, "tpa-received",
                Messages.placeholder("player", player.getName()),
                Messages.placeholder("seconds", String.valueOf(module.expirySeconds())));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return getTabString(sender, args);
    }
}
