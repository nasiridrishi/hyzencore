package com.hyzensmp.core.module.economy;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/** {@code /balance [player]} — show your balance, or another player's with permission. */
public final class BalanceCommand extends HyzenCommand {

    private final EconomyService economy;

    public BalanceCommand(HyzenCore plugin, EconomyService economy) {
        super(plugin, null, false);
        this.economy = economy;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (args.length >= 1) {
            if (!sender.hasPermission("hyzen.economy.balance.others")) {
                plugin.messages().send(sender, "no-permission");
                return;
            }
            OfflinePlayer target = EconomyModule.resolveOffline(args[0]);
            if (target == null) {
                plugin.messages().send(sender, "player-not-found", Messages.placeholder("player", args[0]));
                return;
            }
            plugin.messages().send(sender, "balance-other",
                    Messages.placeholder("player", target.getName() == null ? args[0] : target.getName()),
                    Messages.placeholder("amount", economy.format(economy.balance(target.getUniqueId()))));
            return;
        }
        if (!(sender instanceof Player player)) {
            plugin.messages().send(sender, "player-only");
            return;
        }
        plugin.messages().send(player, "balance-self",
                Messages.placeholder("amount", economy.format(economy.balance(player.getUniqueId()))));
    }
}
