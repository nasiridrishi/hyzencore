package com.hyzensmp.core.module.shop;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/** {@code /shop} — open the server shop GUI. */
public final class ShopCommand extends HyzenCommand {

    private final ShopModule shop;

    public ShopCommand(HyzenCore plugin, ShopModule shop) {
        super(plugin, null, true);
        this.shop = shop;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        Player player = player(sender);
        shop.openMenu(player);
    }
}
