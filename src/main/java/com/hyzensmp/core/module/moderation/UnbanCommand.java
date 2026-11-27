package com.hyzensmp.core.module.moderation;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;

import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;

/** {@code /unban <player> [reason...]}, also answering vanilla's {@code /pardon}. */
public final class UnbanCommand extends HyzenCommand {

    private final ModerationModule module;

    public UnbanCommand(HyzenCore plugin, ModerationModule module) {
        super(plugin, ModerationModule.BAN, false);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (!module.available()) {
            plugin.messages().send(sender, "ban-unavailable");
            return;
        }
        if (args.length < 1) {
            plugin.messages().send(sender, "unban-usage");
            return;
        }
        String reason = args.length == 1 ? null : String.join(" ", Arrays.copyOfRange(args, 1, args.length)).trim();
        if (reason != null && reason.length() > ModerationModule.MAX_REASON) {
            plugin.messages().send(sender, "ban-reason-too-long",
                    Messages.placeholder("max", String.valueOf(ModerationModule.MAX_REASON)));
            return;
        }
        module.resolve(args[0], false).thenAccept(target -> {
            if (target == null) {
                plugin.messages().send(sender, "unban-not-banned", Messages.placeholder("player", args[0]));
                return;
            }
            module.unban(sender, target, reason);
        }).exceptionally(error -> {
            plugin.messages().send(sender, "ban-failed");
            plugin.getLogger().warning("Unban lookup for " + args[0] + " failed: " + error.getMessage());
            return null;
        });
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return args.length == 1 ? matching(module.bannedNames(), args[0]) : List.of();
    }

    static List<String> matching(Iterable<String> names, String typed) {
        String prefix = typed.toLowerCase();
        TreeSet<String> out = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String name : names) {
            if (name.toLowerCase().startsWith(prefix)) {
                out.add(name);
            }
        }
        return List.copyOf(out);
    }
}
