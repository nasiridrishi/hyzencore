package com.hyzensmp.core.module.social;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** {@code /friend} opens the menu; {@code add|remove|accept|deny <player>} and {@code list}. */
final class FriendCommand extends HyzenCommand {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final List<String> SUBCOMMANDS = List.of("add", "remove", "accept", "deny", "list");

    private final FriendsModule module;

    FriendCommand(HyzenCore plugin, FriendsModule module) {
        super(plugin, "hyzen.friends.use", true);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        Player player = player(sender);
        if (!module.available()) {
            plugin.messages().send(player, "friend-unavailable");
            return;
        }
        if (args.length == 0) {
            openMenu(plugin, module, player);
            return;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("list") && args.length == 1) {
            list(player);
            return;
        }
        if (args.length != 2 || !SUBCOMMANDS.contains(sub) || sub.equals("list")) {
            plugin.messages().send(player, "friend-usage");
            return;
        }
        String name = args[1];
        if (!NAME.matcher(name).matches()) {
            plugin.messages().send(player, "friend-unknown-player", Messages.placeholder("player", name));
            return;
        }
        switch (sub) {
            case "add" -> add(player, name);
            case "accept" -> accept(plugin, module, player, name);
            case "deny" -> deny(plugin, module, player, name);
            default -> remove(player, name);
        }
    }

    static void openMenu(HyzenCore plugin, FriendsModule module, Player player) {
        module.overview(player.getUniqueId())
                .thenAccept(overview -> Schedulers.entity(plugin, player,
                        () -> new FriendsMenu(plugin, module, player, overview).open(), () -> { }))
                .exceptionally(error -> fail(plugin, player, "menu", error));
    }

    private void add(Player player, String name) {
        Player online = visiblePlayer(player, name);
        if (online != null && online.equals(player)) {
            plugin.messages().send(player, "friend-self");
            return;
        }
        module.request(player, online, name).thenAccept(result -> {
            TagResolver who = Messages.placeholder("player", result.name() == null ? name : result.name());
            switch (result.outcome()) {
                case SENT -> {
                    plugin.messages().send(player, "friend-request-sent", who);
                    if (!module.firstNoticeIn(player.getUniqueId(), result.other())) {
                        return;
                    }
                    module.tell(result.other(), "friend-request-received", Messages.placeholder("player", player.getName()),
                            FriendsModule.clickable("accept", "/friend accept " + player.getName()),
                            FriendsModule.clickable("deny", "/friend deny " + player.getName()));
                }
                case ACCEPTED -> accepted(plugin, module, player, result);
                default -> refused(plugin, module, player, result.outcome(), who);
            }
        }).exceptionally(error -> fail(plugin, player, "add", error));
    }

    static void accept(HyzenCore plugin, FriendsModule module, Player player, String name) {
        module.accept(player, name).thenAccept(result -> {
            if (result.outcome() == FriendRepository.Outcome.ACCEPTED) {
                accepted(plugin, module, player, result);
            } else {
                refused(plugin, module, player, result.outcome(),
                        Messages.placeholder("player", result.name() == null ? name : result.name()));
            }
        }).exceptionally(error -> fail(plugin, player, "accept", error));
    }

    static void deny(HyzenCore plugin, FriendsModule module, Player player, String name) {
        module.deny(player, name).thenAccept(result -> {
            if (result.outcome() == FriendRepository.Outcome.REMOVED) {
                plugin.messages().send(player, "friend-denied", Messages.placeholder("player", result.name()));
            } else {
                plugin.messages().send(player, "friend-no-request", Messages.placeholder("player", name));
            }
        }).exceptionally(error -> fail(plugin, player, "deny", error));
    }

    private void remove(Player player, String name) {
        module.remove(player, name).thenAccept(result -> {
            switch (result.outcome()) {
                case REMOVED -> plugin.messages().send(player, "friend-removed", Messages.placeholder("player", result.name()));
                case CANCELLED -> plugin.messages().send(player, "friend-request-cancelled", Messages.placeholder("player", result.name()));
                default -> plugin.messages().send(player, "friend-not-friends", Messages.placeholder("player", name));
            }
        }).exceptionally(error -> fail(plugin, player, "remove", error));
    }

    private void list(Player player) {
        module.overview(player.getUniqueId()).thenAccept(overview -> Schedulers.entity(plugin, player, () -> {
            List<String> on = new ArrayList<>();
            List<String> off = new ArrayList<>();
            for (FriendRepository.Entry friend : overview.friends()) {
                Player other = Bukkit.getPlayer(friend.uuid());
                (other != null && player.canSee(other) ? on : off).add(friend.name() == null ? "?" : friend.name());
            }
            if (on.isEmpty() && off.isEmpty()) {
                plugin.messages().send(player, "friend-list-empty");
            } else {
                plugin.messages().send(player, "friend-list",
                        Messages.placeholder("count", String.valueOf(overview.friends().size())),
                        Messages.placeholder("max", String.valueOf(module.maxFriends())),
                        Messages.placeholder("online", on.isEmpty() ? "-" : String.join(", ", on)),
                        Messages.placeholder("offline", off.isEmpty() ? "-" : String.join(", ", off)));
            }
            if (!overview.incoming().isEmpty()) {
                plugin.messages().send(player, "friend-requests-waiting",
                        Messages.placeholder("count", String.valueOf(overview.incoming().size())));
            }
        }, () -> { })).exceptionally(error -> fail(plugin, player, "list", error));
    }

    private static void accepted(HyzenCore plugin, FriendsModule module, Player player, FriendRepository.Result result) {
        plugin.messages().send(player, "friend-added", Messages.placeholder("player", result.name()));
        module.tell(result.other(), "friend-added", Messages.placeholder("player", player.getName()));
    }

    private static void refused(HyzenCore plugin, FriendsModule module, Player player, FriendRepository.Outcome outcome,
                                TagResolver who) {
        TagResolver max = Messages.placeholder("max", String.valueOf(module.maxFriends()));
        switch (outcome) {
            case UNKNOWN_PLAYER -> plugin.messages().send(player, "friend-unknown-player", who);
            case SELF -> plugin.messages().send(player, "friend-self");
            case ALREADY_FRIENDS -> plugin.messages().send(player, "friend-already", who);
            case ALREADY_SENT -> plugin.messages().send(player, "friend-already-sent", who);
            case SELF_FULL -> plugin.messages().send(player, "friend-full", max);
            case OTHER_FULL -> plugin.messages().send(player, "friend-other-full", who);
            case TOO_MANY_REQUESTS -> plugin.messages().send(player, "friend-too-many-requests",
                    Messages.placeholder("max", String.valueOf(module.maxRequests())));
            default -> plugin.messages().send(player, "friend-no-request", who);
        }
    }

    private static Void fail(HyzenCore plugin, Player player, String what, Throwable error) {
        plugin.messages().send(player, "friend-unavailable");
        plugin.getLogger().warning("Friend " + what + " failed: " + error.getMessage());
        return null;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        String typed = args[args.length - 1].toLowerCase(Locale.ROOT);
        if (args.length == 1) {
            return SUBCOMMANDS.stream().filter(s -> s.startsWith(typed)).toList();
        }
        if (args.length != 2 || !(sender instanceof Player player)) {
            return List.of();
        }
        if (args[0].equalsIgnoreCase("add")) {
            return getTabString(sender, new String[]{args[1]});
        }
        if (args[0].equalsIgnoreCase("remove")) {
            List<String> out = new ArrayList<>();
            for (Map.Entry<UUID, String> friend : module.cached(player.getUniqueId()).entrySet()) {
                if (friend.getValue().toLowerCase(Locale.ROOT).startsWith(typed)) {
                    out.add(friend.getValue());
                }
            }
            return out;
        }
        return List.of();
    }
}
