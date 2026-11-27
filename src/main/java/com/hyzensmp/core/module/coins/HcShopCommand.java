package com.hyzensmp.core.module.coins;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import org.bukkit.command.CommandSender;

/** {@code /hcshop}: spend Hyzen Coins on rare items. */
final class HcShopCommand extends HyzenCommand {

    private final CoinsModule coins;

    HcShopCommand(HyzenCore plugin, CoinsModule coins) {
        super(plugin, null, true);
        this.coins = coins;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        coins.openShop(player(sender));
    }
}
