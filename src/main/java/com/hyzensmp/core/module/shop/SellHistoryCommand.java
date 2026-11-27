package com.hyzensmp.core.module.shop;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import org.bukkit.command.CommandSender;

/** {@code /sellhistory}: the player's own sales to the server, newest first. */
public final class SellHistoryCommand extends HyzenCommand {

    private final ShopModule shop;

    public SellHistoryCommand(HyzenCore plugin, ShopModule shop) {
        super(plugin, null, true);
        this.shop = shop;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        shop.openSellHistory(player(sender));
    }
}
