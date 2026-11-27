package com.hyzensmp.core.module.staff;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/** {@code /staffchat <message>} sends to staff; {@code /staffchat} alone toggles where your chat goes. */
public final class StaffChatCommand extends HyzenCommand {

    private final StaffModule module;

    public StaffChatCommand(HyzenCore plugin, StaffModule module) {
        super(plugin, StaffModule.SEE, false);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (args.length > 0) {
            module.staffChat(sender, String.join(" ", args));
            return;
        }
        if (sender instanceof Player player) {
            module.toggleStaffChat(player);
        } else {
            plugin.messages().send(sender, "staffchat-usage");
        }
    }
}
