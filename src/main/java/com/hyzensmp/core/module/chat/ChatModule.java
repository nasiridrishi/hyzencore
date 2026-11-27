package com.hyzensmp.core.module.chat;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.module.crates.CratesModule;
import com.hyzensmp.core.module.social.ClanModule;
import com.hyzensmp.core.module.staff.StaffModule;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import com.hyzensmp.core.util.Schedulers;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.cacheddata.CachedMetaData;
import net.luckperms.api.event.user.UserDataRecalculateEvent;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.RegisteredServiceProvider;

/**
 * Renders LuckPerms rank prefixes/suffixes into chat ({@code S26}). Uses Paper's
 * {@link AsyncChatEvent} renderer so the formatting is applied per-viewer and stays off the
 * main thread.
 *
 * <p>Player messages are passed through as a pre-built {@link Component}, never re-parsed, so a
 * message containing literal {@code <red>} or {@code &c} renders as plain text (no colour, and no
 * MiniMessage {@code <click>}/{@code <hover>} injection).
 *
 * <p>Folia-safe: the event is async, LuckPerms cached-metadata reads are thread-safe, and the
 * renderer touches no world state.
 */
public final class ChatModule implements Module, Listener {

    private static final java.util.regex.Pattern COLOR = java.util.regex.Pattern.compile("#[0-9a-fA-F]{6}(:#[0-9a-fA-F]{6})*");

    private final MiniMessage mini = MiniMessage.miniMessage();
    private LuckPerms luckPerms;
    private HyzenCore plugin;
    private String format;

    @Override
    public String id() {
        return "chat";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.format = plugin.getConfig().getString(
                "modules.chat.format",
                "<name> <dark_gray>»</dark_gray> <white><message></white>");

        RegisteredServiceProvider<LuckPerms> provider =
                plugin.getServer().getServicesManager().getRegistration(LuckPerms.class);
        if (provider == null) {
            plugin.getLogger().warning("LuckPerms not found; chat ranks disabled (vanilla chat).");
            return;
        }
        this.luckPerms = provider.getProvider();
        this.plugin = plugin;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        // A rank change (lp user ... parent set) re-styles the tab entry without a relog.
        luckPerms.getEventBus().subscribe(plugin, UserDataRecalculateEvent.class, event -> {
            Player player = plugin.getServer().getPlayer(event.getUser().getUniqueId());
            if (player != null) {
                Schedulers.entity(plugin, player, () -> styleTab(player), () -> { });
            }
        });
        for (Player online : plugin.getServer().getOnlinePlayers()) {
            styleTab(online);
        }
        plugin.getLogger().info("Hooked into LuckPerms for chat ranks.");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        styleTab(event.getPlayer());
    }

    /** Re-applies the tab entry, e.g. after vanish changes the staff marker. */
    public void restyle(Player player) {
        if (luckPerms != null) {
            styleTab(player);
        }
    }

    /** Tab shows the coloured name, and a higher tab-order sorts the player nearer the top. */
    private void styleTab(Player player) {
        Component name = styledName(player);
        if (plugin.modules().get("staff") instanceof StaffModule staff) {
            name = name.append(staff.tabMarker(player.getUniqueId()));
        }
        player.playerListName(name);
        player.setPlayerListOrder(tabOrder(player));
    }

    /** The rank's {@code name-color} meta: one hex colour, or two joined by ':' for a gradient. */
    private Component styledName(Player player) {
        String color = meta(player).getMetaValue("name-color");
        if (color == null || !COLOR.matcher(color).matches()) {
            return Component.text(player.getName());
        }
        String tag = color.contains(":") ? "gradient:" + color : "color:" + color;
        return mini.deserialize("<" + tag + "><name>", Placeholder.unparsed("name", player.getName()));
    }

    private int tabOrder(Player player) {
        return meta(player).getMetaValue("tab-order", Integer::parseInt).orElse(0);
    }

    private CachedMetaData meta(Player player) {
        return luckPerms.getPlayerAdapter(Player.class).getMetaData(player);
    }

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        event.renderer((source, sourceDisplayName, message, viewer) -> {
            Component prefix = fromMeta(prefixOf(source));
            Component suffix = fromMeta(suffixOf(source));
            return mini.deserialize(format,
                    Placeholder.component("clan", plugin.modules().get("clans") instanceof ClanModule clans
                            ? clans.chatTag(source.getUniqueId()) : Component.empty()),
                    Placeholder.component("cosmetic", plugin.modules().get("crates") instanceof CratesModule crates
                            ? crates.chatTag(source.getUniqueId()) : Component.empty()),
                    Placeholder.component("prefix", prefix),
                    Placeholder.component("suffix", suffix),
                    Placeholder.component("name", styledName(source)),
                    Placeholder.component("message", message));
        });
    }

    private String prefixOf(Player player) {
        return luckPerms.getPlayerAdapter(Player.class).getMetaData(player).getPrefix();
    }

    private String suffixOf(Player player) {
        return luckPerms.getPlayerAdapter(Player.class).getMetaData(player).getSuffix();
    }

    /** Deserialize a LuckPerms meta value (MiniMessage), or empty when unset. */
    private Component fromMeta(String value) {
        return (value == null || value.isEmpty()) ? Component.empty() : mini.deserialize(value);
    }
}
