package com.hyzensmp.core.module.shop;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.List;

/** {@code /sell} opens the sell window, {@code /sell hand} sells the held stack. */
public final class SellCommand extends HyzenCommand {

    private final ShopModule shop;

    public SellCommand(HyzenCore plugin, ShopModule shop) {
        super(plugin, null, true);
        this.shop = shop;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        Player player = player(sender);
        if (args.length == 0) {
            shop.openSellWindow(player);
        } else if (args.length == 1 && args[0].equalsIgnoreCase("hand")) {
            shop.sellHeld(player);
        } else {
            plugin.messages().send(player, "sell-usage");
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return args.length == 1 && "hand".startsWith(args[0].toLowerCase()) ? List.of("hand") : List.of();
    }
}
