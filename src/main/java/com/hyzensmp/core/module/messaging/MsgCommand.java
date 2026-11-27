package com.hyzensmp.core.module.messaging;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.module.chatfilter.ChatFilterModule;
import com.hyzensmp.core.settings.Setting;
import com.hyzensmp.core.util.Messages;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.List;

/** {@code /msg <player> <message>} — send a private message. */
public final class MsgCommand extends HyzenCommand {

    /** Staff can reach a player who turned private messages off. */
    static final String BYPASS = "hyzen.settings.bypass";


    private final MessagingModule module;

    public MsgCommand(HyzenCore plugin, MessagingModule module) {
        super(plugin, null, true);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        Player player = player(sender);
        if (args.length < 2) {
            plugin.messages().send(player, "msg-usage");
            return;
        }
        Player target = visiblePlayer(sender, args[0]);
        if (target == null) {
            plugin.messages().send(player, "player-not-found", Messages.placeholder("player", args[0]));
            return;
        }
        if (target.equals(player)) {
            plugin.messages().send(player, "msg-self");
            return;
        }
        String body = String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length));
        deliver(plugin, player, target, body);
        module.remember(player, target);
    }

    /** Send one private message both ways. Shared with /r so the formatting can never drift apart. */
    static void deliver(HyzenCore plugin, Player from, Player to, String body) {
        if (!ChatFilterModule.allows(plugin, from, body, ChatFilterModule.Source.MSG)) {
            return;
        }
        if (!plugin.settings().enabled(to.getUniqueId(), Setting.MESSAGES) && !from.hasPermission(BYPASS)) {
            plugin.messages().send(from, "msg-not-accepting", Messages.placeholder("player", to.getName()));
            return;
        }
        // Plain component: the body is never parsed as MiniMessage, so players cannot inject
        // colour, <click> handlers or fake system text into someone else's chat.
        Component message = Component.text(body);
        plugin.messages().sendRaw(from, plugin.getConfig().getString("modules.messaging.format-outgoing",
                        "<gray>[<white>me</white> <dark_gray>-></dark_gray> <white><player></white>]</gray> <white><message></white>"),
                Messages.placeholder("player", to.getName()),
                Placeholder.component("message", message));
        plugin.messages().sendRaw(to, plugin.getConfig().getString("modules.messaging.format-incoming",
                        "<gray>[<white><player></white> <dark_gray>-></dark_gray> <white>me</white>]</gray> <white><message></white>"),
                Messages.placeholder("player", from.getName()),
                Placeholder.component("message", message));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return getTabString(sender, args);
    }
}
