package com.hyzensmp.core.module.staff;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import org.bukkit.command.CommandSender;

/** {@code /staffmode}: vanish, flight and no damage while moderating. */
public final class StaffModeCommand extends HyzenCommand {

    private final StaffModule module;

    public StaffModeCommand(HyzenCore plugin, StaffModule module) {
        super(plugin, StaffModule.MODE, true);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        module.toggleStaffMode(player(sender));
    }
}
