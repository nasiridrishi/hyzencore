package com.hyzensmp.core.module.shop;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;

/** {@code /sellall [item]} — sell every sellable item, or all of one named item. */
public final class SellAllCommand extends HyzenCommand {

    private final ShopModule shop;

    public SellAllCommand(HyzenCore plugin, ShopModule shop) {
        super(plugin, null, true);
        this.shop = shop;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        Player player = player(sender);
        if (args.length == 0) {
            shop.sellEverything(player);
            return;
        }
        Material material = shop.sellableMaterial(args[0]);
        if (material == null) {
            plugin.messages().send(player, "shop-not-sellable",
                    Messages.placeholder("item", args[0].toLowerCase().replace('_', ' ')));
            return;
        }
        shop.sellCount(player, material, Integer.MAX_VALUE, SellLedger.Source.SELLALL);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length != 1) {
            return List.of();
        }
        String prefix = args[0].toLowerCase();
        List<String> out = new ArrayList<>();
        for (String name : shop.sellableNames()) {
            if (name.startsWith(prefix)) {
                out.add(name);
            }
        }
        return out;
    }
}
