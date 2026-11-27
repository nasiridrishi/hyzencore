package com.hyzensmp.core.module.leaderboards;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** {@code /leaderboard [category] [period]}, plus {@code reset}, {@code refresh} and {@code inspect} for admins. */
final class LeaderboardCommand extends HyzenCommand {

    private static final int TOP_N = 10;

    private final LeaderboardsModule module;

    LeaderboardCommand(HyzenCore plugin, LeaderboardsModule module) {
        super(plugin, null, false);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        String first = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        if (first.equals("reset") || first.equals("refresh") || first.equals("inspect")) {
            if (!sender.hasPermission(LeaderboardsModule.ADMIN)) {
                plugin.messages().send(sender, "no-permission");
                return;
            }
            admin(sender, first, args);
            return;
        }
        Category category = args.length >= 1 ? Category.of(args[0]) : module.defaultCategory();
        Period period = args.length >= 2 ? Period.of(args[1]) : module.defaultPeriod();
        if (category == null || period == null || args.length > 2) {
            plugin.messages().send(sender, "leaderboard-usage");
            return;
        }
        if (sender instanceof Player player) {
            new LeaderboardMenu(plugin, module, player, category, period).open();
        } else {
            list(sender, category, period);
        }
    }

    private void list(CommandSender sender, Category category, Period period) {
        Boards.Board board = module.boards().get(category, period);
        plugin.messages().send(sender, "leaderboard-header",
                Messages.placeholder("category", category.label.toLowerCase(Locale.ROOT)),
                Messages.placeholder("period", period.phrase));
        if (board.entries().isEmpty()) {
            plugin.messages().send(sender, "leaderboard-empty");
            return;
        }
        for (int rank = 1; rank <= Math.min(TOP_N, board.entries().size()); rank++) {
            Boards.Entry entry = board.at(rank);
            plugin.messages().send(sender, "leaderboard-line",
                    Messages.placeholder("rank", String.valueOf(rank)),
                    Messages.placeholder("player", module.name(entry)),
                    Messages.placeholder("value", module.format(category, entry.value())));
        }
    }

    private void admin(CommandSender sender, String action, String[] args) {
        switch (action) {
            case "refresh" -> {
                if (!module.refresh(Set.of(), false, sender)) {
                    plugin.messages().send(sender, "leaderboard-busy");
                }
            }
            case "reset" -> {
                Period period = args.length == 2 ? Period.of(args[1]) : null;
                if (period == null || !period.resets()) {
                    plugin.messages().send(sender, "leaderboard-admin-usage");
                    return;
                }
                if (!module.refresh(EnumSet.of(period), true, sender)) {
                    plugin.messages().send(sender, "leaderboard-busy");
                }
            }
            default -> inspect(sender, args);
        }
    }

    private void inspect(CommandSender sender, String[] args) {
        if (args.length != 2) {
            plugin.messages().send(sender, "leaderboard-admin-usage");
            return;
        }
        OfflinePlayer target = Bukkit.getPlayerExact(args[1]);
        if (target == null) {
            target = Bukkit.getOfflinePlayerIfCached(args[1]);
        }
        if (target == null) {
            plugin.messages().send(sender, "leaderboard-unknown-player", Messages.placeholder("player", args[1]));
            return;
        }
        String name = target.getName() == null ? args[1] : target.getName();
        plugin.messages().send(sender, "leaderboard-inspect-header", Messages.placeholder("player", name));
        if (module.hidden(target.getUniqueId())) {
            plugin.messages().send(sender, "leaderboard-inspect-hidden", Messages.placeholder("player", name));
        }
        Boards boards = module.boards();
        for (Category category : Category.values()) {
            List<String> parts = new ArrayList<>();
            for (Period period : Period.values()) {
                Boards.Board board = boards.get(category, period);
                int rank = board.rankOf(target.getUniqueId());
                BigDecimal value = rank == 0 ? null : board.at(rank).value();
                parts.add(period.label + " " + (value == null ? "none" : module.format(category, value) + " (#" + rank + ")"));
            }
            plugin.messages().send(sender, "leaderboard-inspect-line",
                    Messages.placeholder("category", category.label),
                    Messages.placeholder("values", String.join(", ", parts)));
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> options = new ArrayList<>();
        if (args.length == 1) {
            for (Category category : Category.values()) {
                options.add(category.id);
            }
            if (sender.hasPermission(LeaderboardsModule.ADMIN)) {
                options.addAll(List.of("reset", "refresh", "inspect"));
            }
        } else if (args.length == 2) {
            String first = args[0].toLowerCase(Locale.ROOT);
            if (first.equals("inspect") && sender.hasPermission(LeaderboardsModule.ADMIN)) {
                return getTabString(sender, new String[]{args[1]});
            }
            for (Period period : Period.values()) {
                if (!first.equals("reset") || period.resets()) {
                    options.add(period.id);
                }
            }
        }
        String prefix = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        return options.stream().filter(option -> option.startsWith(prefix)).toList();
    }
}
