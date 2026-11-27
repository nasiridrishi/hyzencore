package com.hyzensmp.core.module.economy;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.settings.Setting;
import com.hyzensmp.core.util.Messages;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.math.BigDecimal;
import java.util.List;

/** {@code /pay <player> <amount>} — transfer money to an online player (atomic). */
public final class PayCommand extends HyzenCommand {

    private final EconomyService economy;

    public PayCommand(HyzenCore plugin, EconomyService economy) {
        super(plugin, null, true);
        this.economy = economy;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        Player player = player(sender);
        if (args.length < 2) {
            plugin.messages().send(player, "pay-usage");
            return;
        }
        Player target = visiblePlayer(sender, args[0]);
        if (target == null) {
            plugin.messages().send(player, "player-not-found", Messages.placeholder("player", args[0]));
            return;
        }
        if (target.equals(player)) {
            plugin.messages().send(player, "pay-self");
            return;
        }
        if (!plugin.settings().enabled(target.getUniqueId(), Setting.PAYMENTS)) {
            plugin.messages().send(player, "pay-not-accepting", Messages.placeholder("player", target.getName()));
            return;
        }
        BigDecimal amount = EconomyModule.parseAmount(args[1]);
        if (amount == null) {
            plugin.messages().send(player, "pay-invalid-amount");
            return;
        }
        switch (economy.transfer(player.getUniqueId(), target.getUniqueId(), amount)) {
            case OK -> {
                plugin.messages().send(player, "pay-sent",
                        Messages.placeholder("amount", economy.format(amount)),
                        Messages.placeholder("player", target.getName()));
                plugin.messages().send(target, "pay-received",
                        Messages.placeholder("amount", economy.format(amount)),
                        Messages.placeholder("player", player.getName()));
            }
            case INSUFFICIENT_FUNDS -> plugin.messages().send(player, "pay-insufficient",
                    Messages.placeholder("amount", economy.format(economy.balance(player.getUniqueId()))));
            case INVALID_AMOUNT -> plugin.messages().send(player, "pay-invalid-amount");
            case NOT_READY -> plugin.messages().send(player, "economy-not-ready");
            case UNAVAILABLE -> plugin.messages().send(player, "economy-unavailable");
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return getTabString(sender, args);
    }
}
