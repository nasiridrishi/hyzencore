package com.hyzensmp.core.module.tpa;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/** {@code /tptoggle} — toggle whether you receive teleport requests. */
public final class TpToggleCommand extends HyzenCommand {

    private final TpaModule module;

    public TpToggleCommand(HyzenCore plugin, TpaModule module) {
        super(plugin, null, true);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        Player player = player(sender);
        boolean accepting = module.toggleAccepting(player);
        plugin.messages().send(player, accepting ? "tpa-toggle-on" : "tpa-toggle-off");
    }
}
