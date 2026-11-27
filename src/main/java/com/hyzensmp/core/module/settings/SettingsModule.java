package com.hyzensmp.core.module.settings;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.command.HyzenCommand;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.settings.Setting;
import io.papermc.paper.event.player.AsyncChatEvent;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

/** {@code /settings} and the one preference no command owns: hiding public chat. */
public final class SettingsModule implements Module, Listener {

    private HyzenCore plugin;

    @Override
    public String id() {
        return "settings";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        new HyzenCommand(plugin, null, true) {
            @Override
            protected void run(CommandSender sender, String label, String[] args) {
                new SettingsMenu(plugin, player(sender)).open();
            }
        }.register("settings");
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    /** Hides other players' lines from a viewer with public chat off; their own line still shows. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        Player source = event.getPlayer();
        event.viewers().removeIf(viewer -> viewer instanceof Player player && !player.equals(source)
                && !plugin.settings().enabled(player.getUniqueId(), Setting.PUBLIC_CHAT));
    }
}
