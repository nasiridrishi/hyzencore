package com.hyzensmp.core.module.welcome;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.module.arrival.ArrivalModule;
import com.hyzensmp.core.module.rewards.RewardsModule;
import com.hyzensmp.core.util.Schedulers;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.luckperms.api.LuckPerms;
import org.bukkit.Statistic;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.RegisteredServiceProvider;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Join/leave messages and {@code /rules}. Join and leave lines carry the player's LuckPerms rank
 * prefix so they read consistently with chat, and a player's very first join gets its own broadcast
 * plus a short private guide once their first RTP lands.
 *
 * <p>Folia-safe: join and quit fire on the joining player's own thread, LuckPerms cached-metadata
 * reads are thread-safe, and nothing here touches world state.
 */
public final class WelcomeModule implements Module, Listener {

    private static final long REJOIN_GUIDE_TICKS = 60L;

    private final MiniMessage mini = MiniMessage.miniMessage();
    private final Set<UUID> awaitingLanding = ConcurrentHashMap.newKeySet();

    private HyzenCore plugin;
    private LuckPerms luckPerms;
    private boolean showRank;
    private boolean joinLeave;

    @Override
    public String id() {
        return "welcome";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        this.showRank = plugin.getConfig().getBoolean("modules.welcome.show-rank-in-join-leave", true);
        this.joinLeave = plugin.getConfig().getBoolean("modules.welcome.join-leave-messages", false);

        RegisteredServiceProvider<LuckPerms> provider =
                plugin.getServer().getServicesManager().getRegistration(LuckPerms.class);
        if (provider != null) {
            this.luckPerms = provider.getProvider();
        } else if (showRank && joinLeave) {
            plugin.getLogger().warning("LuckPerms not found; join/leave messages will omit rank prefixes.");
        }

        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        new RulesCommand(plugin).register("rules");
        if (plugin.modules().get("arrival") instanceof ArrivalModule arrival) {
            arrival.onLanding(this::landed);
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        boolean firstJoin = !player.hasPlayedBefore();

        event.joinMessage(firstJoin ? render("first-join-broadcast", player) : joinLeave ? render("join-message", player) : null);

        long fallback = 20L * plugin.getConfig().getInt("modules.welcome.guide-fallback-seconds", 20);
        // Anyone with less playtime than the fallback left before landed() ran; the kit row stops a repeat.
        boolean neverGuided = !firstJoin && player.getStatistic(Statistic.PLAY_ONE_MINUTE) < fallback;
        if (firstJoin || neverGuided) {
            UUID id = player.getUniqueId();
            awaitingLanding.add(id);
            Schedulers.entityLater(plugin, player, () -> landed(player), () -> awaitingLanding.remove(id),
                    firstJoin ? fallback : REJOIN_GUIDE_TICKS);
        }
    }

    /** The first-join RTP lands a few seconds after join; a guide sent at join would scroll away under it. */
    private void landed(Player player) {
        if (!awaitingLanding.remove(player.getUniqueId())) {
            return;
        }
        RewardsModule rewards = plugin.modules().get("rewards") instanceof RewardsModule module ? module : null;
        RewardsModule.KitResult kit = rewards == null ? RewardsModule.KitResult.UNAVAILABLE : rewards.starterKit(player);
        if (kit == RewardsModule.KitResult.ALREADY) {
            return;
        }
        Runnable guide = () -> {
            for (String line : plugin.getConfig().getStringList("modules.welcome.first-join-message")) {
                plugin.messages().sendRaw(player, line, Placeholder.unparsed("player", player.getName()));
            }
            if (rewards != null) {
                rewards.introduce(player, kit);
            }
        };
        int delay = plugin.getConfig().getInt("modules.welcome.guide-delay-ticks", 0);
        if (delay <= 0) {
            guide.run();
        } else {
            Schedulers.entityLater(plugin, player, guide, () -> { }, delay);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        awaitingLanding.remove(event.getPlayer().getUniqueId());
        event.quitMessage(joinLeave ? render("quit-message", event.getPlayer()) : null);
    }

    /** Build a join/leave line from a message key, with rank prefix and player name filled in. */
    private Component render(String key, Player player) {
        return plugin.messages().render(key,
                Placeholder.component("prefix", prefixOf(player)),
                Placeholder.unparsed("player", player.getName()));
    }

    private Component prefixOf(Player player) {
        if (!showRank || luckPerms == null) {
            return Component.empty();
        }
        String prefix = luckPerms.getPlayerAdapter(Player.class).getMetaData(player).getPrefix();
        return (prefix == null || prefix.isEmpty()) ? Component.empty() : mini.deserialize(prefix);
    }
}
