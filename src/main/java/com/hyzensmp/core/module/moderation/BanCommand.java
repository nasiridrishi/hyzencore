package com.hyzensmp.core.module.moderation;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** {@code /ban <player> <reason...> <duration|blacklist>}. The /sus menu calls this exact syntax. */
public final class BanCommand extends HyzenCommand {

    static final String BLACKLIST = "blacklist";
    private static final List<String> LENGTHS = List.of("30m", "1h", "12h", "1d", "3d", "7d", "14d", "30d");

    private final ModerationModule module;

    public BanCommand(HyzenCore plugin, ModerationModule module) {
        super(plugin, ModerationModule.BAN, false);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (!module.available()) {
            plugin.messages().send(sender, "ban-unavailable");
            return;
        }
        if (args.length < 3) {
            boolean reasonMissing = args.length == 2
                    && (args[1].equalsIgnoreCase(BLACKLIST) || Durations.parse(args[1]) != null);
            plugin.messages().send(sender, reasonMissing ? "ban-no-reason" : "ban-usage");
            return;
        }
        String last = args[args.length - 1];
        Duration length = null;
        if (last.equalsIgnoreCase(BLACKLIST)) {
            if (!sender.hasPermission(ModerationModule.PERMANENT)) {
                plugin.messages().send(sender, "ban-no-blacklist");
                return;
            }
        } else {
            length = Durations.parse(last);
            if (length == null) {
                plugin.messages().send(sender, "ban-bad-duration", Messages.placeholder("input", last));
                return;
            }
            if (length.compareTo(module.maxLength()) > 0) {
                plugin.messages().send(sender, "ban-too-long",
                        Messages.placeholder("max", module.maxLength().toDays() + "d"));
                return;
            }
        }
        String reason = String.join(" ", Arrays.copyOfRange(args, 1, args.length - 1)).trim();
        if (reason.length() > ModerationModule.MAX_REASON) {
            plugin.messages().send(sender, "ban-reason-too-long",
                    Messages.placeholder("max", String.valueOf(ModerationModule.MAX_REASON)));
            return;
        }
        Duration chosen = length;
        module.resolve(args[0], false).thenAccept(target -> {
            if (target == null) {
                plugin.messages().send(sender, "ban-unknown-player", Messages.placeholder("player", args[0]));
                return;
            }
            if (sender instanceof Player player && player.getUniqueId().equals(target.uuid())) {
                plugin.messages().send(sender, "ban-self");
                return;
            }
            module.ban(sender, target, reason, chosen);
        }).exceptionally(error -> {
            plugin.messages().send(sender, "ban-failed");
            plugin.getLogger().warning("Ban lookup for " + args[0] + " failed: " + error.getMessage());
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
        if (BLACKLIST.startsWith(prefix) && sender.hasPermission(ModerationModule.PERMANENT)) {
            out.add(BLACKLIST);
        }
        return out;
    }
}
