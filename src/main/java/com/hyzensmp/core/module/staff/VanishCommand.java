package com.hyzensmp.core.module.staff;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import org.bukkit.command.CommandSender;

/** {@code /vanish}: hide from players who are not staff. */
public final class VanishCommand extends HyzenCommand {

    private final StaffModule module;

    public VanishCommand(HyzenCore plugin, StaffModule module) {
        super(plugin, StaffModule.VANISH, true);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        module.toggleVanish(player(sender));
    }
}
