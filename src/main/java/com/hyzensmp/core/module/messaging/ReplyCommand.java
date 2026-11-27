package com.hyzensmp.core.module.messaging;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/** {@code /r <message>} — reply to whoever you last exchanged a private message with. */
public final class ReplyCommand extends HyzenCommand {

    private final MessagingModule module;

    public ReplyCommand(HyzenCore plugin, MessagingModule module) {
        super(plugin, null, true);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        Player player = player(sender);
        if (args.length == 0) {
            plugin.messages().send(player, "reply-usage");
            return;
        }
        Player target = module.replyTargetOf(player);
        if (target == null) {
            plugin.messages().send(player, "reply-nobody");
            return;
        }
        MsgCommand.deliver(plugin, player, target, String.join(" ", args));
        module.remember(player, target);
    }
}
