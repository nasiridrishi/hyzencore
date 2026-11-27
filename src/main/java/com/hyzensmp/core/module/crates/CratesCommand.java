package com.hyzensmp.core.module.crates;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** {@code /crates} opens the crate, {@code /crates give <player> <keys> [ref]} grants free keys (staff, votes, the store). */
final class CratesCommand extends HyzenCommand {

    static final String ADMIN = "hyzen.crates.admin";
    private static final int MAX_GIVE = 1000;
    private static final int MAX_REF = 100;

    private final CratesModule module;

    CratesCommand(HyzenCore plugin, CratesModule module) {
        super(plugin, "hyzen.crates.use", false);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (!module.available()) {
            plugin.messages().send(sender, "crates-unavailable");
            return;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("give")) {
            if (!sender.hasPermission(ADMIN)) {
                plugin.messages().send(sender, "no-permission");
            } else if (args.length < 3 || args.length > 4) {
                plugin.messages().send(sender, "crates-give-usage");
            } else {
                give(sender, args[1], args[2], args.length == 4 ? args[3] : null);
            }
            return;
        }
        if (args.length > 0) {
            plugin.messages().send(sender, sender.hasPermission(ADMIN) ? "crates-admin-usage" : "crates-usage");
            return;
        }
        if (!(sender instanceof Player player)) {
            plugin.messages().send(sender, "player-only");
            return;
        }
        CrateMenu.show(module, player);
    }

    private void give(CommandSender sender, String name, String rawCount, String ref) {
        OfflinePlayer target = Bukkit.getPlayerExact(name);
        if (target == null) {
            OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
            target = cached != null && cached.hasPlayedBefore() ? cached : null;
        }
        if (target == null) {
            target = byUuid(name);
        }
        if (target == null) {
            plugin.messages().send(sender, "crates-unknown-player", Messages.placeholder("player", name));
            return;
        }
        int count;
        try {
            count = Integer.parseInt(rawCount);
        } catch (NumberFormatException notANumber) {
            count = 0;
        }
        if (count < 1 || count > MAX_GIVE) {
            plugin.messages().send(sender, "crates-give-invalid", Messages.placeholder("max", String.valueOf(MAX_GIVE)));
            return;
        }
        if (ref != null && ref.length() > MAX_REF) {
            plugin.messages().send(sender, "crates-give-usage");
            return;
        }
        int keys = count;
        String targetName = target.getName() == null ? name : target.getName();
        UUID uuid = target.getUniqueId();
        module.repository().give(uuid, keys, sender.getName(), ref).thenAccept(outcome -> {
            if (outcome == CrateRepository.Outcome.DUPLICATE_REF) {
                plugin.messages().send(sender, "crates-give-replayed", Messages.placeholder("ref", ref));
                plugin.getLogger().info("Crate key grant " + ref + " to " + targetName + " was already given; ignored.");
                return;
            }
            plugin.getLogger().info(sender.getName() + " gave " + targetName + " " + keys + " crate key(s)"
                    + (ref == null ? "" : " (ref " + ref + ")") + ".");
            plugin.messages().send(sender, "crates-given",
                    Messages.placeholder("player", targetName), Messages.placeholder("keys", String.valueOf(keys)));
            Player online = Bukkit.getPlayer(uuid);
            if (online != null) {
                plugin.messages().send(online, "crates-received", Messages.placeholder("keys", String.valueOf(keys)));
            }
        }).exceptionally(error -> {
            plugin.messages().send(sender, "crates-unavailable");
            plugin.getLogger().warning("Crate key grant to " + targetName + " failed: " + error.getMessage());
            return null;
        });
    }

    /** The store and vote sites know a buyer's UUID before that player has ever joined. */
    private static OfflinePlayer byUuid(String raw) {
        try {
            return Bukkit.getOfflinePlayer(UUID.fromString(raw));
        } catch (IllegalArgumentException notUuid) {
            return null;
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission(ADMIN)) {
            return List.of();
        }
        if (args.length == 1) {
            return "give".startsWith(args[0].toLowerCase(Locale.ROOT)) ? List.of("give") : List.of();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("give")) {
            return getTabString(sender, new String[]{args[1]});
        }
        return List.of();
    }
}
