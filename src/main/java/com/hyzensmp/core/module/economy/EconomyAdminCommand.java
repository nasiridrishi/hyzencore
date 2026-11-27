package com.hyzensmp.core.module.economy;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;

import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Stream;

/** {@code /economy <give|take|set> <player> <amount>} — staff balance management. */
public final class EconomyAdminCommand extends HyzenCommand {

    private final EconomyService economy;

    public EconomyAdminCommand(HyzenCore plugin, EconomyService economy) {
        super(plugin, "hyzen.economy.admin", false);
        this.economy = economy;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (args.length < 3) {
            plugin.messages().send(sender, "eco-usage");
            return;
        }
        String action = args[0].toLowerCase();
        if (!action.equals("give") && !action.equals("take") && !action.equals("set")) {
            plugin.messages().send(sender, "eco-usage");
            return;
        }
        OfflinePlayer target = EconomyModule.resolveOffline(args[1]);
        if (target == null) {
            plugin.messages().send(sender, "player-not-found", Messages.placeholder("player", args[1]));
            return;
        }
        BigDecimal amount = EconomyModule.parseAmount(args[2]);
        if (amount == null) {
            plugin.messages().send(sender, "eco-invalid-amount");
            return;
        }

        EconomyService.Result result = switch (action) {
            case "give" -> economy.deposit(target.getUniqueId(), amount);
            case "take" -> economy.withdraw(target.getUniqueId(), amount);
            default -> economy.setBalance(target.getUniqueId(), amount);
        };

        switch (result) {
            case OK -> plugin.messages().send(sender, "eco-done",
                    Messages.placeholder("action", action),
                    Messages.placeholder("amount", economy.format(amount)),
                    Messages.placeholder("player", target.getName() == null ? args[1] : target.getName()),
                    Messages.placeholder("balance", economy.format(economy.balance(target.getUniqueId()))));
            case INSUFFICIENT_FUNDS -> plugin.messages().send(sender, "eco-insufficient");
            case INVALID_AMOUNT -> plugin.messages().send(sender, "eco-invalid-amount");
            case NOT_READY -> plugin.messages().send(sender, "economy-not-ready");
            case UNAVAILABLE -> plugin.messages().send(sender, "economy-unavailable");
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            return Stream.of("give", "take", "set")
                    .filter(s -> s.startsWith(args[0].toLowerCase()))
                    .toList();
        }
        return List.of();
    }
}
