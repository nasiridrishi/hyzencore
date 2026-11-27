package com.hyzensmp.core.module.coins;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.module.coins.CoinSettings.Tier;
import com.hyzensmp.core.module.coins.CoinStore.Action;
import com.hyzensmp.core.util.Messages;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** {@code /hc [player|top]}, and {@code /hc give|take|set <player> <amount>} for staff. */
final class HcCommand extends HyzenCommand {

    private static final int TOP_N = 10;
    private static final long MAX_AMOUNT = 1_000_000_000L;
    private static final List<String> ADMIN = List.of("give", "take", "set");

    private final CoinsModule coins;

    HcCommand(HyzenCore plugin, CoinsModule coins) {
        super(plugin, null, false);
        this.coins = coins;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (!coins.active()) {
            plugin.messages().send(sender, "coins-unavailable");
            return;
        }
        if (!coins.ready()) {
            plugin.messages().send(sender, "coins-loading");
            return;
        }
        if (args.length == 0) {
            if (!(sender instanceof Player player)) {
                plugin.messages().send(sender, "coins-usage");
                return;
            }
            self(player);
            return;
        }
        String first = args[0].toLowerCase(Locale.ROOT);
        if (ADMIN.contains(first)) {
            admin(sender, first, args);
            return;
        }
        if (first.equals("top")) {
            top(sender);
            return;
        }
        if (first.equals("check")) {
            check(sender, args);
            return;
        }
        if (args.length != 1) {
            plugin.messages().send(sender, "coins-usage");
            return;
        }
        OfflinePlayer target = resolve(args[0]);
        if (target == null) {
            plugin.messages().send(sender, "coins-unknown-player", Messages.placeholder("player", args[0]));
            return;
        }
        plugin.messages().send(sender, "coins-balance-other",
                Messages.placeholder("player", name(target, args[0])),
                Messages.placeholder("amount", coins.format(coins.balance(target.getUniqueId()))));
    }

    private void self(Player player) {
        plugin.messages().send(player, "coins-balance-self",
                Messages.placeholder("amount", coins.format(coins.balance(player.getUniqueId()))));
        rate(player, player);
    }

    /** The tier and time to the next coin, as the last accrual second saw it. */
    private void rate(CommandSender viewer, Player player) {
        Activity state = coins.earnings() == null ? null : coins.earnings().state(player.getUniqueId());
        if (state == null || !state.loaded) {
            plugin.messages().send(viewer, "coins-rate-loading");
            return;
        }
        if (state.tier == Tier.NONE) {
            plugin.messages().send(viewer, state.blockedBy.equals("ip") ? "coins-rate-shared" : "coins-rate-vanished");
            return;
        }
        CoinSettings s = coins.settings();
        plugin.messages().send(viewer, "coins-rate",
                Placeholder.component("tier", plugin.messages().render(Earnings.tierKey(state.tier))),
                Messages.placeholder("every", Earnings.duration((long) s.seconds(state.tier))),
                Messages.placeholder("next", Earnings.duration(coins.earnings().secondsToNext(player.getUniqueId(), s))));
    }

    private void check(CommandSender sender, String[] args) {
        if (!sender.hasPermission(CoinsModule.ADMIN_PERMISSION)) {
            plugin.messages().send(sender, "no-permission");
            return;
        }
        Player target = args.length == 2 ? visiblePlayer(sender, args[1]) : null;
        if (target == null) {
            plugin.messages().send(sender, args.length == 2 ? "coins-check-offline" : "coins-check-usage",
                    Messages.placeholder("player", args.length == 2 ? args[1] : ""));
            return;
        }
        Activity state = coins.earnings() == null ? null : coins.earnings().state(target.getUniqueId());
        plugin.messages().send(sender, "coins-check",
                Messages.placeholder("player", target.getName()),
                Messages.placeholder("amount", coins.format(coins.balance(target.getUniqueId()))),
                Messages.placeholder("progress", state == null ? "-" : String.format(Locale.US, "%.3f", state.progress)),
                Messages.placeholder("signals", state == null ? "-" : state.describe(System.currentTimeMillis(), coins.settings())));
        rate(sender, target);
    }

    private void top(CommandSender sender) {
        List<Map.Entry<UUID, Long>> top = coins.top(TOP_N);
        if (top.isEmpty()) {
            plugin.messages().send(sender, "coins-top-empty");
            return;
        }
        plugin.messages().send(sender, "coins-top-header");
        int rank = 1;
        for (Map.Entry<UUID, Long> entry : top) {
            String name = Bukkit.getOfflinePlayer(entry.getKey()).getName();
            plugin.messages().send(sender, "coins-top-line",
                    Messages.placeholder("rank", String.valueOf(rank++)),
                    Messages.placeholder("player", name == null ? "unknown" : name),
                    Messages.placeholder("amount", coins.format(entry.getValue())));
        }
    }

    private void admin(CommandSender sender, String action, String[] args) {
        if (!sender.hasPermission(CoinsModule.ADMIN_PERMISSION)) {
            plugin.messages().send(sender, "no-permission");
            return;
        }
        if (args.length != 3) {
            plugin.messages().send(sender, "coins-admin-usage");
            return;
        }
        OfflinePlayer target = resolve(args[1]);
        if (target == null) {
            plugin.messages().send(sender, "coins-unknown-player", Messages.placeholder("player", args[1]));
            return;
        }
        long amount = amount(args[2], action.equals("set"));
        if (amount < 0) {
            plugin.messages().send(sender, "coins-invalid-amount");
            return;
        }
        String name = name(target, args[1]);
        CoinStore.Result result;
        try {
            result = coins.change(target.getUniqueId(), Action.valueOf(action.toUpperCase(Locale.ROOT)), amount, sender.getName());
        } catch (SQLException failed) {
            plugin.getLogger().warning("Coins: " + sender.getName() + " could not " + action + " " + amount + " for " + name + ": " + failed.getMessage());
            plugin.messages().send(sender, "coins-unavailable");
            return;
        }
        if (result.outcome() != CoinStore.Outcome.OK) {
            plugin.messages().send(sender, "coins-admin-insufficient",
                    Messages.placeholder("player", name),
                    Messages.placeholder("balance", coins.format(result.balance())));
            return;
        }
        plugin.messages().send(sender, "coins-admin-done",
                Messages.placeholder("action", action),
                Messages.placeholder("amount", coins.format(amount)),
                Messages.placeholder("player", name),
                Messages.placeholder("balance", coins.format(result.balance())));
    }

    /** -1 when not a whole number in range; 0 only where {@code allowZero}. */
    private static long amount(String raw, boolean allowZero) {
        try {
            long amount = Long.parseLong(raw);
            return amount > MAX_AMOUNT || amount < (allowZero ? 0 : 1) ? -1 : amount;
        } catch (NumberFormatException notANumber) {
            return -1;
        }
    }

    /** Online first, then the name cache, so no blocking Mojang lookup. */
    private static OfflinePlayer resolve(String name) {
        Player online = Bukkit.getPlayerExact(name);
        return online != null ? online : Bukkit.getOfflinePlayerIfCached(name);
    }

    private static String name(OfflinePlayer player, String typed) {
        return player.getName() == null ? typed : player.getName();
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            out.add("top");
            if (sender.hasPermission(CoinsModule.ADMIN_PERMISSION)) {
                out.addAll(ADMIN);
                out.add("check");
            }
            out.addAll(getTabString(sender, args));
        } else if (args.length == 2 && (ADMIN.contains(args[0].toLowerCase(Locale.ROOT)) || args[0].equalsIgnoreCase("check"))
                && sender.hasPermission(CoinsModule.ADMIN_PERMISSION)) {
            for (Player online : Bukkit.getOnlinePlayers()) {
                if (visibleTo(sender, online)) {
                    out.add(online.getName());
                }
            }
        }
        return out.stream().filter(s -> s.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
    }
}
