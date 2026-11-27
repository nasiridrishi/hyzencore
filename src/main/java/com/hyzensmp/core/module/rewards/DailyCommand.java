package com.hyzensmp.core.module.rewards;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.time.LocalDate;
import java.util.List;
import java.util.stream.Stream;

/** {@code /daily} opens the rewards menu, {@code /daily claim} claims without it, {@code /daily info <player>} is for staff. */
final class DailyCommand extends HyzenCommand {

    static final String ADMIN_PERMISSION = "hyzen.rewards.admin";
    private static final int HISTORY = 10;

    private final RewardsModule module;

    DailyCommand(HyzenCore plugin, RewardsModule module) {
        super(plugin, RewardsModule.DAILY_PERMISSION, false);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (!module.active()) {
            plugin.messages().send(sender, "rewards-unavailable");
            return;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("info")) {
            info(sender, args);
            return;
        }
        if (!(sender instanceof Player player)) {
            plugin.messages().send(sender, "player-only");
            return;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("claim")) {
            module.claimDaily(player, () -> { });
            return;
        }
        if (module.state(player) == null) {
            plugin.messages().send(player, "rewards-loading");
            return;
        }
        new DailyMenu(plugin, module, player).open();
    }

    private void info(CommandSender sender, String[] args) {
        if (!sender.hasPermission(ADMIN_PERMISSION)) {
            plugin.messages().send(sender, "no-permission");
            return;
        }
        if (args.length < 2) {
            plugin.messages().send(sender, "rewards-info-usage");
            return;
        }
        OfflinePlayer target = Bukkit.getPlayerExact(args[1]);
        if (target == null) {
            target = Bukkit.getOfflinePlayerIfCached(args[1]);
        }
        if (target == null) {
            plugin.messages().send(sender, "rewards-info-unknown", Messages.placeholder("player", args[1]));
            return;
        }
        String name = target.getName() == null ? args[1] : target.getName();
        LocalDate today = module.settings().today();
        module.store().load(target.getUniqueId()).thenCombine(module.store().history(target.getUniqueId(), HISTORY),
                (state, recent) -> {
                    Schedulers.global(plugin, () -> plugin.messages().send(sender, "rewards-info",
                            Messages.placeholder("player", name),
                            Messages.placeholder("streak", String.valueOf(state.liveStreak(today))),
                            Messages.placeholder("best", String.valueOf(state.best)),
                            Messages.placeholder("last", state.lastDay == null ? "never" : state.lastDay.toString()),
                            Messages.placeholder("sold", module.economy().format(state.sold)),
                            Messages.placeholder("recent", recent.isEmpty() ? "none" : String.join(", ", recent))));
                    return null;
                }).exceptionally(error -> {
                    plugin.getLogger().warning("Rewards: /daily info failed: " + error.getMessage());
                    Schedulers.global(plugin, () -> plugin.messages().send(sender, "rewards-unavailable"));
                    return null;
                });
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            Stream<String> options = sender.hasPermission(ADMIN_PERMISSION) ? Stream.of("claim", "info") : Stream.of("claim");
            return options.filter(option -> option.startsWith(args[0].toLowerCase())).toList();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("info") && sender.hasPermission(ADMIN_PERMISSION)) {
            return getTabString(sender, new String[] {args[1]});
        }
        return List.of();
    }
}
