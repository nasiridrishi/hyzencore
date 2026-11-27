package com.hyzensmp.core.module.bounty;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** {@code /bounty} opens the board, {@code /bounty <player> [amount]} shows or adds to one, {@code /bounty admin remove <player>} for staff. */
final class BountyCommand extends HyzenCommand {

    private static final String ADMIN = "hyzen.bounty.admin";
    private static final int MENU_LIMIT = 135;

    private final BountyModule module;

    BountyCommand(HyzenCore plugin, BountyModule module) {
        super(plugin, "hyzen.bounty.use", false);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (!module.available()) {
            plugin.messages().send(sender, "bounty-unavailable");
            return;
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("admin")) {
            if (!sender.hasPermission(ADMIN)) {
                plugin.messages().send(sender, "no-permission");
            } else if (args[1].equalsIgnoreCase("remove")) {
                remove(sender, args[2]);
            } else {
                plugin.messages().send(sender, "bounty-admin-usage");
            }
            return;
        }
        if (args.length > 2) {
            plugin.messages().send(sender, "bounty-usage");
            return;
        }
        if (args.length == 1) {
            show(sender, args[0]);
            return;
        }
        if (!(sender instanceof Player player)) {
            plugin.messages().send(sender, "player-only");
            return;
        }
        if (args.length == 0) {
            openMenu(player);
            return;
        }
        place(player, args[0], args[1]);
    }

    private void openMenu(Player player) {
        module.repository().top(MENU_LIMIT)
                .thenAccept(pots -> Schedulers.entity(plugin, player,
                        () -> new BountyMenu(plugin, module, player, pots).open(), () -> { }))
                .exceptionally(error -> fail(player, "menu", error));
    }

    private void place(Player player, String name, String rawAmount) {
        OfflinePlayer target = resolve(player, name);
        if (target == null) {
            plugin.messages().send(player, "bounty-unknown-player", Messages.placeholder("player", name));
            return;
        }
        if (target.getUniqueId().equals(player.getUniqueId())) {
            plugin.messages().send(player, "bounty-self");
            return;
        }
        BigDecimal amount = parseAmount(rawAmount);
        if (amount == null || amount.compareTo(BountySettings.MAX_AMOUNT) > 0) {
            plugin.messages().send(player, "bounty-invalid-amount");
            return;
        }
        BountySettings settings = module.settings();
        EconomyService economy = module.economy();
        if (amount.compareTo(settings.minAmount()) < 0) {
            plugin.messages().send(player, "bounty-too-small", Messages.placeholder("min", economy.format(settings.minAmount())));
            return;
        }
        BigDecimal fee = settings.feeFor(amount);
        String targetName = target.getName() == null ? name : target.getName();
        UUID placer = player.getUniqueId();
        module.repository().place(target.getUniqueId(), targetName, placer, player.getName(), amount, fee, economy)
                .thenAccept(placed -> {
                    switch (placed.result()) {
                        case OK -> {
                            economy.refresh(placer);
                            plugin.messages().send(player, fee.signum() > 0 ? "bounty-placed-fee" : "bounty-placed",
                                    Messages.placeholder("amount", economy.format(amount)),
                                    Messages.placeholder("fee", economy.format(fee)),
                                    Messages.placeholder("player", targetName),
                                    Messages.placeholder("pot", economy.format(placed.pot())));
                            Player online = Bukkit.getPlayer(target.getUniqueId());
                            if (online != null) {
                                plugin.messages().send(online, "bounty-placed-on-you",
                                        Messages.placeholder("amount", economy.format(amount)),
                                        Messages.placeholder("player", player.getName()),
                                        Messages.placeholder("pot", economy.format(placed.pot())));
                            }
                        }
                        case INSUFFICIENT_FUNDS -> plugin.messages().send(player, "bounty-insufficient",
                                Messages.placeholder("cost", economy.format(amount.add(fee))),
                                Messages.placeholder("balance", economy.format(economy.balance(placer))));
                        case NOT_READY -> plugin.messages().send(player, "economy-not-ready");
                        default -> plugin.messages().send(player, "bounty-unavailable");
                    }
                })
                .exceptionally(error -> fail(player, "place", error));
    }

    private void show(CommandSender sender, String name) {
        OfflinePlayer target = resolve(sender, name);
        if (target == null) {
            plugin.messages().send(sender, "bounty-unknown-player", Messages.placeholder("player", name));
            return;
        }
        String targetName = target.getName() == null ? name : target.getName();
        module.repository().pot(target.getUniqueId()).thenAccept(pot -> {
            if (pot.total().signum() == 0) {
                plugin.messages().send(sender, "bounty-none-on", Messages.placeholder("player", targetName));
                return;
            }
            plugin.messages().send(sender, "bounty-on",
                    Messages.placeholder("player", targetName),
                    Messages.placeholder("amount", module.economy().format(pot.total())),
                    Messages.placeholder("placers", String.valueOf(pot.placers())));
        }).exceptionally(error -> fail(sender, "show", error));
    }

    private void remove(CommandSender sender, String name) {
        OfflinePlayer target = resolve(sender, name);
        if (target == null) {
            plugin.messages().send(sender, "bounty-unknown-player", Messages.placeholder("player", name));
            return;
        }
        String targetName = target.getName() == null ? name : target.getName();
        EconomyService economy = module.economy();
        module.repository().remove(target.getUniqueId(), sender.getName(), economy).thenAccept(removed -> {
            if (removed.placements() == 0) {
                plugin.messages().send(sender, "bounty-none-on", Messages.placeholder("player", targetName));
                return;
            }
            economy.refresh(removed.placers().toArray(UUID[]::new));
            plugin.getLogger().info(sender.getName() + " removed " + removed.placements() + " bounty placement(s) on "
                    + targetName + ", refunding " + removed.refunded().toPlainString() + ".");
            plugin.messages().send(sender, "bounty-removed",
                    Messages.placeholder("player", targetName),
                    Messages.placeholder("amount", economy.format(removed.refunded())),
                    Messages.placeholder("count", String.valueOf(removed.placements())));
        }).exceptionally(error -> fail(sender, "remove", error));
    }

    private static OfflinePlayer resolve(CommandSender sender, String name) {
        Player online = visiblePlayer(sender, name);
        if (online != null) {
            return online;
        }
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
        return cached != null && (cached.hasPlayedBefore() || cached.isOnline()) ? cached : null;
    }

    private static BigDecimal parseAmount(String raw) {
        try {
            BigDecimal amount = new BigDecimal(raw.replace(",", "").replace("_", ""));
            return amount.signum() <= 0 || amount.scale() > EconomyService.SCALE ? null : amount.setScale(EconomyService.SCALE);
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        String typed = args[args.length - 1].toLowerCase(Locale.ROOT);
        if (args.length == 1) {
            List<String> out = new ArrayList<>(getTabString(sender, args));
            if (sender.hasPermission(ADMIN) && "admin".startsWith(typed)) {
                out.add("admin");
            }
            return out;
        }
        if (args[0].equalsIgnoreCase("admin") && sender.hasPermission(ADMIN)) {
            if (args.length == 2) {
                return "remove".startsWith(typed) ? List.of("remove") : List.of();
            }
            if (args.length == 3) {
                return getTabString(sender, new String[]{args[2]});
            }
        }
        return List.of();
    }

    private Void fail(CommandSender sender, String what, Throwable error) {
        plugin.messages().send(sender, "bounty-unavailable");
        plugin.getLogger().warning("Bounty " + what + " failed: " + error.getMessage());
        return null;
    }
}
