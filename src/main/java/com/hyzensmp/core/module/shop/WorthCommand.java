package com.hyzensmp.core.module.shop;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;

/** {@code /worth} prices the held item, {@code /worth <item>} a named one, and {@code /worth list} or an empty hand opens the table. */
public final class WorthCommand extends HyzenCommand {

    private static final String LIST = "list";

    private final ShopModule shop;

    public WorthCommand(HyzenCore plugin, ShopModule shop) {
        super(plugin, null, true);
        this.shop = shop;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        Player player = player(sender);
        if (args.length == 0) {
            ItemStack hand = player.getInventory().getItemInMainHand();
            if (hand.getType().isAir()) {
                shop.openPriceTable(player);
            } else {
                shop.sendWorth(player, hand.getType(), hand.getAmount());
            }
            return;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase(LIST)) {
            shop.openPriceTable(player);
            return;
        }
        String typed = String.join("_", args);
        Material material = Material.matchMaterial(typed);
        if (material == null || !material.isItem()) {
            plugin.messages().send(player, "worth-unknown",
                    Messages.placeholder("item", String.join(" ", args).toLowerCase()));
            return;
        }
        shop.sendWorth(player, material, 0);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length != 1) {
            return List.of();
        }
        String prefix = args[0].toLowerCase();
        List<String> out = new ArrayList<>();
        if (LIST.startsWith(prefix)) {
            out.add(LIST);
        }
        for (String name : shop.sellableNames()) {
            if (name.startsWith(prefix)) {
                out.add(name);
            }
        }
        return out;
    }
}
