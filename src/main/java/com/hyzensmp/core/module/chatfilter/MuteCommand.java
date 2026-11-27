package com.hyzensmp.core.module.chatfilter;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.module.moderation.Durations;
import com.hyzensmp.core.util.Messages;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** {@code /mute <player> <reason...> <duration>}, the same shape as /ban. */
public final class MuteCommand extends HyzenCommand {

    private static final List<String> LENGTHS = List.of("10m", "30m", "1h", "6h", "12h", "1d", "3d", "7d");

    private final ChatFilterModule module;

    public MuteCommand(HyzenCore plugin, ChatFilterModule module) {
        super(plugin, ChatFilterModule.MUTE, false);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (!module.available()) {
            plugin.messages().send(sender, "mute-unavailable");
            return;
        }
        if (args.length < 3) {
            boolean reasonMissing = args.length == 2 && Durations.parse(args[1]) != null;
            plugin.messages().send(sender, reasonMissing ? "mute-no-reason" : "mute-usage");
            return;
        }
        String last = args[args.length - 1];
        Duration length = Durations.parse(last);
        if (length == null) {
            plugin.messages().send(sender, "mute-bad-duration", Messages.placeholder("input", last));
            return;
        }
        if (length.compareTo(module.maxLength()) > 0) {
            plugin.messages().send(sender, "mute-too-long", Messages.placeholder("max", module.maxLength().toDays() + "d"));
            return;
        }
        String reason = String.join(" ", Arrays.copyOfRange(args, 1, args.length - 1)).trim();
        if (reason.length() > ChatFilterModule.MAX_REASON) {
            plugin.messages().send(sender, "mute-reason-too-long",
                    Messages.placeholder("max", String.valueOf(ChatFilterModule.MAX_REASON)));
            return;
        }
        module.resolve(args[0]).thenAccept(target -> {
            if (target == null) {
                plugin.messages().send(sender, "mute-unknown-player", Messages.placeholder("player", args[0]));
                return;
            }
            if (sender instanceof Player player && player.getUniqueId().equals(target.uuid())) {
                plugin.messages().send(sender, "mute-self");
                return;
            }
            module.mute(sender, target, reason, length);
        }).exceptionally(error -> {
            plugin.messages().send(sender, "mute-failed");
            plugin.getLogger().warning("Mute lookup for " + args[0] + " failed: " + error.getMessage());
            return null;
        });
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            return getTabString(sender, args);
        }
        if (args.length < 3) {
            return List.of();
        }
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (String length : LENGTHS) {
            if (length.startsWith(prefix)) {
                out.add(length);
            }
        }
        return out;
    }
}
