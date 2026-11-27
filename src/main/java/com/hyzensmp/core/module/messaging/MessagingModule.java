package com.hyzensmp.core.module.messaging;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Private messages: {@code /msg} and {@code /r}. Keeps the last conversation partner per player so
 * {@code /r} replies to whoever spoke to you most recently, which is the behaviour every player
 * already expects from other servers.
 *
 * <p>Message bodies are passed to the renderer as plain text and never re-parsed as MiniMessage, so
 * a player cannot inject colour codes, {@code <click>} handlers or fake formatting into someone
 * else's chat. Same rule as {@link com.hyzensmp.core.module.chat.ChatModule}.
 */
public final class MessagingModule implements Module, Listener {

    /** Who each player last exchanged a message with, for /r. */
    private final Map<UUID, UUID> replyTarget = new ConcurrentHashMap<>();
    /** A vanished player who messaged this one, so they can be replied to without being findable. */
    private final Map<UUID, UUID> hiddenSender = new ConcurrentHashMap<>();

    private HyzenCore plugin;

    @Override
    public String id() {
        return "messaging";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        new MsgCommand(plugin, this).register("msg");
        new ReplyCommand(plugin, this).register("reply");
    }

    /** Record a two-way conversation so either side can /r. */
    void remember(Player from, Player to) {
        replyTarget.put(from.getUniqueId(), to.getUniqueId());
        replyTarget.put(to.getUniqueId(), from.getUniqueId());
        if (!to.canSee(from)) {
            hiddenSender.put(to.getUniqueId(), from.getUniqueId());
        }
    }

    /** The player this sender would /r to, or null if there is none or they are offline. */
    Player replyTargetOf(Player sender) {
        UUID target = replyTarget.get(sender.getUniqueId());
        Player online = target == null ? null : plugin.getServer().getPlayer(target);
        if (online != null && !sender.canSee(online) && !target.equals(hiddenSender.get(sender.getUniqueId()))) {
            return null;
        }
        return online;
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        // Drop the leaver's own entry. Entries pointing AT them are left alone and simply resolve to
        // null on lookup, which keeps this O(1) instead of scanning the whole map on every quit.
        replyTarget.remove(event.getPlayer().getUniqueId());
        hiddenSender.remove(event.getPlayer().getUniqueId());
    }
}
