package com.hyzensmp.core.module.social;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.module.chatfilter.ChatFilterModule;
import com.hyzensmp.core.util.Messages;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** {@code /clan [create|invite|accept|leave|kick|disband|chat|info]}, and {@code /clan admin disband <clan>} for staff. */
final class ClanCommand extends HyzenCommand {

    private static final String ADMIN = "hyzen.clans.admin";
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{3,16}");
    private static final Pattern TAG = Pattern.compile("[A-Za-z]{2,5}");
    private static final List<String> SUBCOMMANDS = List.of("create", "invite", "accept", "leave", "kick", "disband", "chat", "info");

    private final ClanModule module;

    ClanCommand(HyzenCore plugin, ClanModule module) {
        super(plugin, "hyzen.clans.use", false);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (!module.ready()) {
            plugin.messages().send(sender, "clan-unavailable");
            return;
        }
        String sub = args.length == 0 ? "info" : args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("admin")) {
            admin(sender, args);
            return;
        }
        if (!(sender instanceof Player player)) {
            plugin.messages().send(sender, "player-only");
            return;
        }
        switch (sub) {
            case "create" -> {
                if (args.length != 3) {
                    plugin.messages().send(player, "clan-usage");
                } else {
                    create(player, args[1], args[2]);
                }
            }
            case "invite" -> {
                if (args.length != 2) {
                    plugin.messages().send(player, "clan-usage");
                } else {
                    invite(player, args[1]);
                }
            }
            case "accept" -> accept(player, args.length > 1 ? args[1] : null);
            case "leave" -> leave(player);
            case "kick" -> {
                if (args.length != 2) {
                    plugin.messages().send(player, "clan-usage");
                } else {
                    kick(player, args[1]);
                }
            }
            case "disband" -> disband(player, args.length > 1 && args[1].equalsIgnoreCase("confirm"));
            case "chat" -> {
                if (args.length == 1) {
                    module.toggleChat(player);
                } else {
                    module.chat(player, String.join(" ", Arrays.copyOfRange(args, 1, args.length)));
                }
            }
            case "info" -> info(player, args.length > 1 ? args[1] : null);
            default -> plugin.messages().send(player, "clan-usage");
        }
    }

    private void create(Player player, String name, String tag) {
        if (!NAME.matcher(name).matches()) {
            plugin.messages().send(player, "clan-invalid-name");
            return;
        }
        if (!TAG.matcher(tag).matches()) {
            plugin.messages().send(player, "clan-invalid-tag");
            return;
        }
        if (module.reserved(name) || module.reserved(tag)) {
            plugin.messages().send(player, "clan-reserved");
            return;
        }
        if (module.clanOf(player.getUniqueId()) != null) {
            plugin.messages().send(player, "clan-already-in");
            return;
        }
        if (!ChatFilterModule.allows(plugin, player, name + " " + tag, ChatFilterModule.Source.COMMAND)) {
            return;
        }
        module.create(player, name, tag).thenAccept(created -> {
            TagResolver[] what = {Messages.placeholder("clan", name), Messages.placeholder("tag", tag)};
            switch (created.outcome()) {
                case OK -> {
                    plugin.getLogger().info(player.getName() + " created clan " + name + " [" + tag + "]"
                            + (module.cost().signum() > 0 ? " for " + module.cost().toPlainString() : "") + ".");
                    plugin.messages().send(player, "clan-created", what);
                }
                case INSUFFICIENT_FUNDS -> {
                    var economy = module.economy();
                    plugin.messages().send(player, "clan-insufficient",
                            Messages.placeholder("cost", economy == null ? module.cost().toPlainString() : economy.format(module.cost())));
                }
                default -> refused(player, created.outcome(), what);
            }
        }).exceptionally(error -> {
            ClanRepository.Outcome conflict = ClanRepository.conflict(error);
            if (conflict != null) {
                refused(player, conflict, new TagResolver[]{Messages.placeholder("clan", name), Messages.placeholder("tag", tag)});
                return null;
            }
            return fail(player, "create", error);
        });
    }

    private void invite(Player player, String name) {
        Clan clan = module.clanOf(player.getUniqueId());
        if (clan == null) {
            plugin.messages().send(player, "clan-none");
            return;
        }
        if (!clan.owner().equals(player.getUniqueId())) {
            plugin.messages().send(player, "clan-not-owner");
            return;
        }
        Player target = visiblePlayer(player, name);
        if (target == null) {
            plugin.messages().send(player, "player-not-found", Messages.placeholder("player", name));
            return;
        }
        if (target.equals(player)) {
            plugin.messages().send(player, "clan-self");
            return;
        }
        if (module.clanOf(target.getUniqueId()) != null) {
            plugin.messages().send(player, "clan-target-in-clan", Messages.placeholder("player", target.getName()));
            return;
        }
        if (clan.members().size() >= module.maxMembers()) {
            plugin.messages().send(player, "clan-full", Messages.placeholder("max", String.valueOf(module.maxMembers())));
            return;
        }
        if (!module.invite(player, clan, target)) {
            plugin.messages().send(player, "clan-invite-pending", Messages.placeholder("player", target.getName()));
            return;
        }
        String seconds = String.valueOf(module.inviteSeconds());
        plugin.messages().send(player, "clan-invite-sent", Messages.placeholder("player", target.getName()),
                Messages.placeholder("seconds", seconds));
        plugin.messages().send(target, "clan-invite-received", Messages.placeholder("player", player.getName()),
                Messages.placeholder("clan", clan.name()), Messages.placeholder("tag", clan.tag()),
                Messages.placeholder("seconds", seconds), FriendsModule.clickable("accept", "/clan accept " + clan.name()));
    }

    private void accept(Player player, String clanName) {
        if (module.clanOf(player.getUniqueId()) != null) {
            plugin.messages().send(player, "clan-already-in");
            return;
        }
        Clan clan = module.takeInvite(player.getUniqueId(), clanName);
        if (clan == null) {
            plugin.messages().send(player, "clan-no-invite");
            return;
        }
        module.join(player, clan).thenAccept(outcome -> {
            switch (outcome) {
                case OK -> {
                    Clan now = module.clanOf(player.getUniqueId());
                    module.tellClan(now == null ? clan : now, "clan-joined",
                            Messages.placeholder("player", player.getName()), Messages.placeholder("clan", clan.name()));
                }
                case FULL -> plugin.messages().send(player, "clan-full", Messages.placeholder("max", String.valueOf(module.maxMembers())));
                case IN_CLAN -> plugin.messages().send(player, "clan-already-in");
                default -> plugin.messages().send(player, "clan-no-invite");
            }
        }).exceptionally(error -> {
            if (ClanRepository.conflict(error) != null) {
                plugin.messages().send(player, "clan-already-in");
                return null;
            }
            return fail(player, "accept", error);
        });
    }

    private void leave(Player player) {
        Clan clan = module.clanOf(player.getUniqueId());
        if (clan == null) {
            plugin.messages().send(player, "clan-none");
            return;
        }
        if (clan.owner().equals(player.getUniqueId())) {
            plugin.messages().send(player, "clan-owner-cannot-leave");
            return;
        }
        module.removeMember(clan, player.getUniqueId()).thenAccept(outcome -> {
            if (outcome != ClanRepository.Outcome.OK) {
                plugin.messages().send(player, "clan-none");
                return;
            }
            plugin.messages().send(player, "clan-left", Messages.placeholder("clan", clan.name()));
            Clan now = module.clanOf(clan.owner());
            if (now != null) {
                module.tellClan(now, "clan-member-left", Messages.placeholder("player", player.getName()));
            }
        }).exceptionally(error -> fail(player, "leave", error));
    }

    private void kick(Player player, String name) {
        Clan clan = module.clanOf(player.getUniqueId());
        if (clan == null) {
            plugin.messages().send(player, "clan-none");
            return;
        }
        if (!clan.owner().equals(player.getUniqueId())) {
            plugin.messages().send(player, "clan-not-owner");
            return;
        }
        UUID target = null;
        String targetName = name;
        for (Map.Entry<UUID, String> member : clan.members().entrySet()) {
            if (member.getValue().equalsIgnoreCase(name) && !member.getKey().equals(clan.owner())) {
                target = member.getKey();
                targetName = member.getValue();
            }
        }
        if (target == null) {
            plugin.messages().send(player, "clan-not-member", Messages.placeholder("player", name));
            return;
        }
        UUID kicked = target;
        String kickedName = targetName;
        module.removeMember(clan, kicked).thenAccept(outcome -> {
            if (outcome != ClanRepository.Outcome.OK) {
                plugin.messages().send(player, "clan-not-member", Messages.placeholder("player", kickedName));
                return;
            }
            Player online = Bukkit.getPlayer(kicked);
            if (online != null) {
                plugin.messages().send(online, "clan-kicked", Messages.placeholder("clan", clan.name()));
            }
            Clan now = module.clanOf(clan.owner());
            if (now != null) {
                module.tellClan(now, "clan-member-kicked", Messages.placeholder("player", kickedName));
            }
        }).exceptionally(error -> fail(player, "kick", error));
    }

    private void disband(Player player, boolean confirmed) {
        Clan clan = module.clanOf(player.getUniqueId());
        if (clan == null) {
            plugin.messages().send(player, "clan-none");
            return;
        }
        if (!clan.owner().equals(player.getUniqueId())) {
            plugin.messages().send(player, "clan-not-owner");
            return;
        }
        if (!confirmed) {
            plugin.messages().send(player, "clan-disband-confirm", Messages.placeholder("clan", clan.name()),
                    FriendsModule.clickable("confirm", "/clan disband confirm"));
            return;
        }
        disbandNow(player, clan, player.getName());
    }

    private void disbandNow(CommandSender sender, Clan clan, String by) {
        module.disband(clan).thenAccept(outcome -> {
            if (outcome != ClanRepository.Outcome.OK) {
                plugin.messages().send(sender, "clan-unknown", Messages.placeholder("clan", clan.name()));
                return;
            }
            plugin.getLogger().info(by + " disbanded clan " + clan.name() + " [" + clan.tag() + "].");
            module.tellClan(clan, "clan-disbanded", Messages.placeholder("clan", clan.name()));
            if (!(sender instanceof Player player) || !clan.members().containsKey(player.getUniqueId())) {
                plugin.messages().send(sender, "clan-disbanded", Messages.placeholder("clan", clan.name()));
            }
        }).exceptionally(error -> fail(sender, "disband", error));
    }

    private void info(Player player, String name) {
        Clan clan = name == null ? module.clanOf(player.getUniqueId()) : module.byName(name);
        if (clan == null) {
            plugin.messages().send(player, name == null ? "clan-none-help" : "clan-unknown", Messages.placeholder("clan", name == null ? "" : name));
            return;
        }
        plugin.messages().send(player, "clan-info",
                Messages.placeholder("clan", clan.name()),
                Messages.placeholder("tag", clan.tag()),
                Messages.placeholder("owner", clan.members().getOrDefault(clan.owner(), "?")),
                Messages.placeholder("count", String.valueOf(clan.members().size())),
                Messages.placeholder("max", String.valueOf(module.maxMembers())),
                Messages.placeholder("members", String.join(", ", module.sortedMembers(clan, player))));
    }

    private void admin(CommandSender sender, String[] args) {
        if (!sender.hasPermission(ADMIN)) {
            plugin.messages().send(sender, "no-permission");
            return;
        }
        if (args.length != 3 || !args[1].equalsIgnoreCase("disband")) {
            plugin.messages().send(sender, "clan-admin-usage");
            return;
        }
        Clan clan = module.byName(args[2]);
        if (clan == null) {
            plugin.messages().send(sender, "clan-unknown", Messages.placeholder("clan", args[2]));
            return;
        }
        disbandNow(sender, clan, sender.getName() + " (staff)");
    }

    private void refused(Player player, ClanRepository.Outcome outcome, TagResolver[] what) {
        switch (outcome) {
            case IN_CLAN -> plugin.messages().send(player, "clan-already-in");
            case NAME_TAKEN -> plugin.messages().send(player, "clan-name-taken", what);
            case TAG_TAKEN -> plugin.messages().send(player, "clan-tag-taken", what);
            default -> plugin.messages().send(player, "economy-not-ready");
        }
    }

    private Void fail(CommandSender sender, String what, Throwable error) {
        plugin.messages().send(sender, "clan-unavailable");
        plugin.getLogger().warning("Clan " + what + " failed: " + error.getMessage());
        return null;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        String typed = args[args.length - 1].toLowerCase(Locale.ROOT);
        if (args.length == 1) {
            List<String> out = new ArrayList<>(SUBCOMMANDS.stream().filter(s -> s.startsWith(typed)).toList());
            if (sender.hasPermission(ADMIN) && "admin".startsWith(typed)) {
                out.add("admin");
            }
            return out;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (args.length == 2 && sub.equals("invite")) {
            return getTabString(sender, new String[]{args[1]});
        }
        if (args.length == 2 && sub.equals("kick") && sender instanceof Player player) {
            Clan clan = module.clanOf(player.getUniqueId());
            if (clan == null) {
                return List.of();
            }
            return clan.members().entrySet().stream()
                    .filter(e -> !e.getKey().equals(clan.owner()) && e.getValue().toLowerCase(Locale.ROOT).startsWith(typed))
                    .map(Map.Entry::getValue).toList();
        }
        if (args.length == 2 && sub.equals("admin") && sender.hasPermission(ADMIN)) {
            return "disband".startsWith(typed) ? List.of("disband") : List.of();
        }
        return List.of();
    }
}
