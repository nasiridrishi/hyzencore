package com.hyzensmp.core.command;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Cooldowns;
import com.hyzensmp.core.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jspecify.annotations.NonNull;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.logging.Level;

/**
 * Base for HyzenCore commands. Centralises the permission check, the player-only check, and
 * error handling so every module's command behaves consistently and never leaks a stack trace
 * to a player.
 */
public abstract class HyzenCommand implements CommandExecutor, TabCompleter {

    protected final HyzenCore plugin;
    private final String permission;
    private final boolean playerOnly;

    protected HyzenCommand(HyzenCore plugin, String permission, boolean playerOnly) {
        this.plugin = plugin;
        this.permission = permission;
        this.playerOnly = playerOnly;
    }

    /** Bind this executor to a command declared in plugin.yml. */
    public final void register(String name) {
        PluginCommand command = plugin.getCommand(name);
        if (command == null) {
            plugin.getLogger().warning("Command '" + name + "' is not declared in plugin.yml; not registered.");
            return;
        }
        command.setExecutor(this);
        command.setTabCompleter(this);
    }

    @Override
    public final boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (permission != null && !sender.hasPermission(permission)) {
            plugin.messages().send(sender, "no-permission");
            return true;
        }
        if (playerOnly && !(sender instanceof Player)) {
            plugin.messages().send(sender, "player-only");
            return true;
        }
        long wait = plugin.cooldowns().remaining(sender, command.getName());
        if (wait > 0) {
            plugin.messages().send(sender, "cooldown",
                    Messages.placeholder("seconds", String.valueOf(Cooldowns.toSeconds(wait))),
                    Messages.placeholder("command", command.getName()));
            return true;
        }
        try {
            run(sender, label, args);
            plugin.cooldowns().stamp(sender, command.getName());
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "Error executing /" + label + " " + String.join(" ", args), e);
            plugin.messages().send(sender, "internal-error");
        }
        return true;
    }

    /** Command body. Permission and player-only are already enforced. */
    protected abstract void run(CommandSender sender, String label, String[] args);

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return Collections.emptyList();
    }

    /** Helper: the sender as a Player (only valid when constructed player-only). */
    protected Player player(CommandSender sender) {
        return (Player) sender;
    }

    @NonNull
    protected static List<String> getTabString(CommandSender sender, String[] args) {
        if (args.length == 1) {
            List<String> out = new ArrayList<>();
            String prefix = args[0].toLowerCase();
            for (Player online : Bukkit.getOnlinePlayers()) {
                if (!online.equals(sender) && visibleTo(sender, online) && online.getName().toLowerCase().startsWith(prefix)) {
                    out.add(online.getName());
                }
            }
            return out;
        }
        return List.of();
    }

    /** The online player called {@code name}, or null if there is none or {@code viewer} cannot see them (vanish). */
    protected static Player visiblePlayer(CommandSender viewer, String name) {
        Player target = Bukkit.getPlayerExact(name);
        return target != null && visibleTo(viewer, target) ? target : null;
    }

    /** Console and command blocks see everyone; a player sees whoever they have not had hidden from them. */
    public static boolean visibleTo(CommandSender viewer, Player target) {
        return !(viewer instanceof Player player) || player.canSee(target);
    }
}
