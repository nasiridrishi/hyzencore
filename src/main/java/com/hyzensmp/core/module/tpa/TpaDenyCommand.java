package com.hyzensmp.core.module.tpa;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/** {@code /tpdeny [player]} — reject a pending request (latest if unspecified). */
public final class TpaDenyCommand extends HyzenCommand {

    private final TpaModule module;

    public TpaDenyCommand(HyzenCore plugin, TpaModule module) {
        super(plugin, null, true);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        Player player = player(sender);
        TpaRequest request;
        if (args.length >= 1) {
            OfflinePlayer requester = Bukkit.getPlayerExact(args[0]);
            if (requester == null) {
                plugin.messages().send(player, "tpa-none-from", Messages.placeholder("player", args[0]));
                return;
            }
            request = module.take(player.getUniqueId(), requester.getUniqueId());
        } else {
            request = module.takeLatest(player.getUniqueId());
        }
        if (request == null) {
            plugin.messages().send(player, "tpa-none-pending");
            return;
        }
        plugin.messages().send(player, "tpa-denied");
        Player requester = Bukkit.getPlayer(request.requester());
        if (requester != null) {
            plugin.messages().send(requester, "tpa-denied-by", Messages.placeholder("player", player.getName()));
        }
    }
}
