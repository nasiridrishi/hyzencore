package com.hyzensmp.core.module.moderation;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.util.Messages;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** {@code /banrollback <staff|console> [confirm]}: lift every still-active ban one staff member issued (#59). */
public final class BanRollbackCommand extends HyzenCommand {

    private static final String CONFIRM = "confirm";
    private static final String CONSOLE_ARG = "console";

    private final ModerationModule module;

    public BanRollbackCommand(HyzenCore plugin, ModerationModule module) {
        super(plugin, ModerationModule.ROLLBACK, false);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (!module.available()) {
            plugin.messages().send(sender, "ban-unavailable");
            return;
        }
        boolean confirmed = args.length == 2 && args[1].equalsIgnoreCase(CONFIRM);
        if (args.length < 1 || args.length > 2 || (args.length == 2 && !confirmed)) {
            plugin.messages().send(sender, "rollback-usage");
            return;
        }
        CompletableFuture<ModerationModule.Target> staff = args[0].equalsIgnoreCase(CONSOLE_ARG)
                ? CompletableFuture.completedFuture(new ModerationModule.Target(null, ModerationModule.CONSOLE))
                : module.resolve(args[0], true);
        staff.thenAccept(target -> {
            if (target == null) {
                plugin.messages().send(sender, "rollback-none", Messages.placeholder("staff", args[0]));
                return;
            }
            if (confirmed) {
                module.rollback(sender, target);
            } else {
                module.previewRollback(sender, target);
            }
        }).exceptionally(error -> {
            plugin.messages().send(sender, "ban-failed");
            plugin.getLogger().warning("Rollback lookup for " + args[0] + " failed: " + error.getMessage());
            return null;
        });
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 2) {
            return CONFIRM.startsWith(args[1].toLowerCase()) ? List.of(CONFIRM) : List.of();
        }
        if (args.length != 1) {
            return List.of();
        }
        List<String> names = new ArrayList<>(module.staffNames());
        names.add(CONSOLE_ARG);
        return UnbanCommand.matching(names, args[0]);
    }
}
