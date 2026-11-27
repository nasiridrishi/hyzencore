package com.hyzensmp.core.module.welcome;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import org.bukkit.command.CommandSender;

import java.util.List;

/** {@code /rules} — print the server rules. Text lives entirely in config, so staff can edit it. */
public final class RulesCommand extends HyzenCommand {

    public RulesCommand(HyzenCore plugin) {
        super(plugin, null, false);
    }

    @Override
    protected void run(CommandSender sender, String label, String[] args) {
        List<String> rules = plugin.getConfig().getStringList("modules.welcome.rules");
        if (rules.isEmpty()) {
            plugin.messages().send(sender, "rules-empty");
            return;
        }
        // Un-prefixed so the block reads as a clean list rather than a wall of chat prefixes.
        for (String line : rules) {
            plugin.messages().sendRaw(sender, line);
        }
    }
}
