package com.hyzensmp.core.util;

import com.hyzensmp.core.HyzenCore;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;

import java.util.HashMap;
import java.util.Map;

/**
 * Loads message strings from config (MiniMessage syntax) and renders them with a shared prefix.
 * Feature code sends by key, so wording and colour live entirely in config.yml.
 */
public final class Messages {

    private final HyzenCore plugin;
    private final MiniMessage mini = MiniMessage.miniMessage();
    private final Map<String, String> messages = new HashMap<>();
    private String prefix = "";

    public Messages(HyzenCore plugin) {
        this.plugin = plugin;
    }

    /** (Re)read the {@code messages:} section from config. */
    public void reload() {
        messages.clear();
        ConfigurationSection section = plugin.getConfig().getConfigurationSection("messages");
        if (section == null) {
            prefix = "";
            return;
        }
        prefix = section.getString("prefix", "");
        for (String key : section.getKeys(false)) {
            if (key.equals("prefix")) {
                continue;
            }
            messages.put(key, section.getString(key, ""));
        }
    }

    /** Send a prefixed message by key. Unknown keys fall back to the raw key, so gaps are visible. */
    public void send(CommandSender target, String key, TagResolver... resolvers) {
        String raw = messages.getOrDefault(key, key);
        target.sendMessage(mini.deserialize(prefix + raw, resolvers));
    }

    /** Send an un-prefixed component built from a MiniMessage string. */
    public void sendRaw(CommandSender target, String miniMessage, TagResolver... resolvers) {
        target.sendMessage(mini.deserialize(miniMessage, resolvers));
    }

    /** Render a message key to a component without sending (for GUIs, item names, etc). */
    public Component render(String key, TagResolver... resolvers) {
        return mini.deserialize(messages.getOrDefault(key, key), resolvers);
    }

    /** Show a message key on the player's action bar (Folia-safe; no scoreboard on Folia). */
    public void actionBar(Player player, String key, TagResolver... resolvers) {
        player.sendActionBar(mini.deserialize(messages.getOrDefault(key, key), resolvers));
    }

    /** Convenience: an unparsed placeholder tag, e.g. {@code placeholder("player", name)}. */
    public static TagResolver placeholder(String name, String value) {
        return Placeholder.unparsed(name, value == null ? "" : value);
    }
}
