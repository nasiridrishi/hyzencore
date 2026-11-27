package com.hyzensmp.core.module.bounty;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.module.combat.CombatModule;
import com.hyzensmp.core.module.economy.EconomyModule;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;

import java.net.InetSocketAddress;
import java.util.UUID;

/** Bounties ({@code S12}): money put on a player's head, paid in full to whoever kills them. */
public final class BountyModule implements Module, Listener {

    private HyzenCore plugin;
    private EconomyService economy;
    private BountyRepository repository;

    @Override
    public String id() {
        return "bounty";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        new BountyCommand(plugin, this).register("bounty");
        if (plugin.database() == null) {
            plugin.getLogger().warning("Bounties inactive: they need storage.type: postgres.");
            return;
        }
        if (!(plugin.modules().get("economy") instanceof EconomyModule economyModule)
                || !economyModule.economy().transactional()) {
            plugin.getLogger().warning("Bounties inactive: the economy module is not active on Postgres.");
            return;
        }
        this.economy = economyModule.economy();
        this.repository = new BountyRepository(plugin.database());
        int days = settings().ipHistoryDays();
        if (days > 0) {
            repository.purgeIps(days).exceptionally(error -> {
                plugin.getLogger().warning("Could not prune old player addresses: " + error.getMessage());
                return 0;
            });
        }
        for (Player online : Bukkit.getOnlinePlayers()) {
            record(online);
        }
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    boolean available() {
        return repository != null;
    }

    BountyRepository repository() {
        return repository;
    }

    EconomyService economy() {
        return economy;
    }

    BountySettings settings() {
        return BountySettings.from(plugin.getConfig().getConfigurationSection("modules.bounty"));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        record(event.getPlayer());
    }

    private void record(Player player) {
        String ip = ip(player);
        if (ip == null) {
            return;
        }
        repository.recordIp(player.getUniqueId(), ip).exceptionally(error -> {
            plugin.getLogger().warning("Could not record " + player.getName() + "'s address for bounties: " + error.getMessage());
            return null;
        });
    }

    /** A death within the combat window of a player hit pays that player, so lava, a fall or a combat log cannot dodge it. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent event) {
        Player victim = event.getEntity();
        UUID target = victim.getUniqueId();
        Player killerOnline = victim.getKiller();
        UUID killer = killerOnline != null ? killerOnline.getUniqueId()
                : plugin.modules().get("combat") instanceof CombatModule combat ? combat.lastAttacker(target) : null;
        if (killer == null || killer.equals(target)) {
            return;
        }
        Player killerPlayer = killerOnline != null ? killerOnline : Bukkit.getPlayer(killer);
        String killerName = killerPlayer != null ? killerPlayer.getName() : Bukkit.getOfflinePlayer(killer).getName();
        String name = killerName == null ? killer.toString() : killerName;
        String killerIp = killerPlayer == null ? null : ip(killerPlayer);
        String targetIp = ip(victim);
        String targetName = victim.getName();
        repository.claim(target, killer, name, killerIp, targetIp, settings(), economy).thenAccept(claimed -> {
            switch (claimed.outcome()) {
                case OK -> {
                    economy.refresh(killer);
                    plugin.getLogger().info(name + " claimed " + claimed.placements() + " bounty placement(s) on "
                            + targetName + " for " + claimed.total().toPlainString() + ".");
                    Schedulers.global(plugin, () -> plugin.getServer().broadcast(plugin.messages().render("bounty-claimed",
                            Messages.placeholder("killer", name),
                            Messages.placeholder("target", targetName),
                            Messages.placeholder("amount", economy.format(claimed.total())))));
                }
                case SHARED_IP, UNKNOWN_IP -> {
                    boolean shared = claimed.outcome() == BountyRepository.Outcome.SHARED_IP;
                    plugin.getLogger().warning("Bounty on " + targetName + " not paid to " + name + ": "
                            + (shared ? "they share an address" : "an address is unknown") + ". It stays up.");
                    Player online = Bukkit.getPlayer(killer);
                    if (online != null) {
                        plugin.messages().send(online, shared ? "bounty-claim-same-ip" : "bounty-claim-unchecked",
                                Messages.placeholder("target", targetName));
                    }
                }
                case NONE -> { }
            }
        }).exceptionally(error -> {
            plugin.getLogger().severe("Could not pay the bounty on " + targetName + " to " + name
                    + "; it stays up: " + error.getMessage());
            return null;
        });
    }

    static String ip(Player player) {
        InetSocketAddress address = player.getAddress();
        if (address == null) {
            return null;
        }
        return address.getAddress() == null ? address.getHostString() : address.getAddress().getHostAddress();
    }
}
