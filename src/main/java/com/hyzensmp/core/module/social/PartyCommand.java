package com.hyzensmp.core.module.social;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** {@code /party [invite|accept|leave|kick|chat]}. */
final class PartyCommand extends HyzenCommand {

    private static final List<String> SUBCOMMANDS = List.of("invite", "accept", "leave", "kick", "chat");

    private final PartyModule module;

    PartyCommand(HyzenCore plugin, PartyModule module) {
        super(plugin, "hyzen.party.use", true);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        Player player = player(sender);
        if (args.length == 0) {
            module.info(player);
            return;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "invite" -> {
                if (args.length != 2) {
                    plugin.messages().send(player, "party-usage");
                    return;
                }
                Player target = visiblePlayer(player, args[1]);
                if (target == null) {
                    plugin.messages().send(player, "player-not-found", Messages.placeholder("player", args[1]));
                } else if (target.equals(player)) {
                    plugin.messages().send(player, "party-self");
                } else {
                    module.invite(player, target);
                }
            }
            case "accept" -> module.accept(player, args.length > 1 ? args[1] : null);
            case "leave" -> module.leave(player);
            case "kick" -> {
                if (args.length != 2) {
                    plugin.messages().send(player, "party-usage");
                } else {
                    module.kick(player, args[1]);
                }
            }
            case "chat" -> {
                if (args.length == 1) {
                    module.toggleChat(player);
                } else {
                    module.chat(player, String.join(" ", Arrays.copyOfRange(args, 1, args.length)));
                }
            }
            default -> plugin.messages().send(player, "party-usage");
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        String typed = args[args.length - 1].toLowerCase(Locale.ROOT);
        if (args.length == 1) {
            return SUBCOMMANDS.stream().filter(s -> s.startsWith(typed)).toList();
        }
        if (args.length == 2 && (args[0].equalsIgnoreCase("invite") || args[0].equalsIgnoreCase("kick"))) {
            return getTabString(sender, new String[]{args[1]});
        }
        return List.of();
    }
}
