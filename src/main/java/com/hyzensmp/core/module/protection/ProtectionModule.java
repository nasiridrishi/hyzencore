package com.hyzensmp.core.module.protection;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Item cooldowns and bans (S31), entity caps and ground-item clear (S23); dupes and hoppers are server config. */
public final class ProtectionModule implements Module, Listener {

    static final String BYPASS = "hyzen.protection.bypass";
    private static final long NOTICE_COOLDOWN_MILLIS = 2000L;

    private final Map<UUID, Long> lastNotice = new ConcurrentHashMap<>();
    private HyzenCore plugin;

    @Override
    public String id() {
        return "protection";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        ConfigurationSection config = plugin.getConfig().getConfigurationSection("modules.protection");
        if (config == null) {
            config = plugin.getConfig().createSection("modules.protection");
        }
        var events = plugin.getServer().getPluginManager();
        events.registerEvents(this, plugin);

        UseCooldowns cooldowns = new UseCooldowns(plugin, UseCooldowns.parse(plugin, config.getConfigurationSection("item-cooldowns")));
        events.registerEvents(cooldowns, plugin);

        ItemBans bans = new ItemBans(this, ItemBans.parse(plugin, config.getConfigurationSection("banned-items")));
        events.registerEvents(bans, plugin);

        EntityCaps caps = new EntityCaps(this, EntityCaps.parse(config.getConfigurationSection("entity-caps")));
        events.registerEvents(caps, plugin);

        GroundItemSweeper sweeper = GroundItemSweeper.from(plugin, config.getConfigurationSection("ground-items"));
        if (sweeper != null) {
            sweeper.start();
        }
        plugin.getLogger().info("Protection: " + cooldowns.size() + " item cooldown(s), " + bans.size()
                + " banned item(s), entity caps " + caps.describe()
                + (sweeper == null ? ", ground-item clear off." : ", " + sweeper.describe() + "."));
    }

    @Override
    public void onDisable(HyzenCore plugin) {
        lastNotice.clear();
    }

    HyzenCore plugin() {
        return plugin;
    }

    /** Rate-limited, since pickup and placement refusals can fire every tick while a key is held. */
    void notice(Player player, String key, TagResolver... resolvers) {
        long now = System.currentTimeMillis();
        Long last = lastNotice.get(player.getUniqueId());
        if (last != null && now - last < NOTICE_COOLDOWN_MILLIS) {
            return;
        }
        lastNotice.put(player.getUniqueId(), now);
        plugin.messages().send(player, key, resolvers);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        lastNotice.remove(event.getPlayer().getUniqueId());
    }
}
