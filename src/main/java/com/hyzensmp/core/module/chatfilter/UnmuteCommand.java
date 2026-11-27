package com.hyzensmp.core.module.chatfilter;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

/** {@code /unmute <player> [reason...]}. */
public final class UnmuteCommand extends HyzenCommand {

    private final ChatFilterModule module;

    public UnmuteCommand(HyzenCore plugin, ChatFilterModule module) {
        super(plugin, ChatFilterModule.MUTE, false);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (!module.available()) {
            plugin.messages().send(sender, "mute-unavailable");
            return;
        }
        if (args.length < 1) {
            plugin.messages().send(sender, "unmute-usage");
            return;
        }
        String reason = args.length == 1 ? null : String.join(" ", Arrays.copyOfRange(args, 1, args.length)).trim();
        if (reason != null && reason.length() > ChatFilterModule.MAX_REASON) {
            plugin.messages().send(sender, "mute-reason-too-long",
                    Messages.placeholder("max", String.valueOf(ChatFilterModule.MAX_REASON)));
            return;
        }
        module.resolve(args[0]).thenAccept(target -> {
            if (target == null) {
                plugin.messages().send(sender, "unmute-not-muted", Messages.placeholder("player", args[0]));
                return;
            }
            module.unmute(sender, target, reason);
        }).exceptionally(error -> {
            plugin.messages().send(sender, "mute-failed");
            plugin.getLogger().warning("Unmute lookup for " + args[0] + " failed: " + error.getMessage());
            return null;
        });
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length != 1) {
            return List.of();
        }
        String prefix = args[0].toLowerCase(Locale.ROOT);
        TreeSet<String> out = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String name : module.mutedNames()) {
            if (name.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                out.add(name);
            }
        }
        return List.copyOf(out);
    }
}
