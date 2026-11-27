package com.hyzensmp.core.module.crates;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/** {@code /cosmetics}: pick which owned chat tag and trail to wear. */
final class CosmeticsCommand extends HyzenCommand {

    private final CratesModule module;

    CosmeticsCommand(HyzenCore plugin, CratesModule module) {
        super(plugin, "hyzen.cosmetics.use", true);
        this.module = module;
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        if (!module.available()) {
            plugin.messages().send(sender, "crates-unavailable");
            return;
        }
        CosmeticsMenu.show(module, (Player) sender);
    }
}
