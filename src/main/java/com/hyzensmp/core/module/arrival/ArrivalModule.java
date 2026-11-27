package com.hyzensmp.core.module.arrival;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.logging.Level;

/** Survivable landings: after an RTP, everything but another player's hit is cancelled. */
public final class ArrivalModule implements Module, Listener {

    private final Map<UUID, Long> protectedUntil = new ConcurrentHashMap<>();
    private final List<Consumer<Player>> landingListeners = new CopyOnWriteArrayList<>();

    private HyzenCore plugin;
    private int durationSeconds;
    private long durationMillis;
    private boolean endOnPvp;
    private boolean extinguishFire;
    private boolean blockVoid;
    private int absorptionLevel;

    @Override
    public String id() {
        return "arrival";
    }

    @Override
    public void onEnable(HyzenCore plugin) throws Exception {
        this.plugin = plugin;
        this.durationSeconds = Math.max(1, plugin.getConfig().getInt("modules.arrival.duration-seconds", 10));
        this.durationMillis = durationSeconds * 1000L;
        this.endOnPvp = plugin.getConfig().getBoolean("modules.arrival.end-on-pvp", true);
        this.extinguishFire = plugin.getConfig().getBoolean("modules.arrival.extinguish-fire", true);
        this.blockVoid = plugin.getConfig().getBoolean("modules.arrival.block-void-damage", false);
        this.absorptionLevel = Math.clamp(plugin.getConfig().getInt("modules.arrival.absorption-level", 0), 0, 10);

        if (!JustRtpArrivals.install(plugin, this, this::landed)) {
            plugin.getLogger().warning("JustRTP is unavailable, so arrival protection is inert. "
                    + "Nothing else is affected.");
            return;
        }
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.getLogger().info("Arrival protection active for " + durationSeconds + "s on RTP landings.");
    }

    @Override
    public void onDisable(HyzenCore plugin) {
        protectedUntil.clear();
    }

    /** Runs on the lander's thread, after the protection message, so a listener's chat reads below it. */
    public void onLanding(Consumer<Player> listener) {
        landingListeners.add(listener);
    }

    private void landed(Player player) {
        protect(player);
        for (Consumer<Player> listener : landingListeners) {
            try {
                listener.accept(player);
            } catch (RuntimeException failed) {
                plugin.getLogger().log(Level.WARNING, "A landing listener failed for " + player.getName(), failed);
            }
        }
    }

    /** Called on the player's own thread: the JustRTP event fires inside the entity scheduler. */
    private void protect(Player player) {
        // A tagged player only lands here via a short hop the combat module let through; never shield a fight.
        if (!plugin.canTrade(player)) {
            return;
        }
        long until = System.currentTimeMillis() + durationMillis;
        protectedUntil.put(player.getUniqueId(), until);

        if (absorptionLevel > 0) {
            // Absorption and resistance are the only effects JustRTP's smooth transition leaves
            // alone; it strips blindness on arrival and slow falling on landing.
            player.addPotionEffect(new PotionEffect(PotionEffectType.ABSORPTION,
                    (int) (durationMillis / 50L), absorptionLevel - 1, false, false, true));
        }
        plugin.messages().send(player, "arrival-protected",
                Messages.placeholder("seconds", String.valueOf(durationSeconds)));

        UUID id = player.getUniqueId();
        // Keyed on the timestamp it created, so a second landing inside the window silences the first.
        Schedulers.entityLater(plugin, player,
                () -> {
                    if (protectedUntil.remove(id, until)) {
                        plugin.messages().send(player, "arrival-protection-over");
                    }
                },
                () -> protectedUntil.remove(id, until),
                durationMillis / 50L);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (protectedUntil.isEmpty()) {
            return;
        }
        Player attacker = event instanceof EntityDamageByEntityEvent byEntity ? playerSource(byEntity) : null;
        boolean victimIsPlayer = event.getEntity() instanceof Player;

        if (endOnPvp && attacker != null && victimIsPlayer && !attacker.equals(event.getEntity())) {
            end(attacker);
        }
        if (!(event.getEntity() instanceof Player victim) || !isProtected(victim.getUniqueId())) {
            return;
        }
        if (attacker != null && !attacker.equals(victim)) {
            // Never cancel a player's hit: CombatModule tags off this same event at NORMAL with
            // ignoreCancelled, so cancelling here would leave both fighters untagged and free to flee.
            if (endOnPvp) {
                end(victim);
            }
            return;
        }
        if (!blockVoid && event.getCause() == EntityDamageEvent.DamageCause.VOID) {
            return;
        }
        event.setCancelled(true);
        if (extinguishFire && isFire(event.getCause())) {
            victim.setFireTicks(0);
        }
    }

    /** Deliberately identical to CombatModule.attackerOf, so tagging and cancelling cannot diverge. */
    private Player playerSource(EntityDamageByEntityEvent event) {
        if (event.getDamager() instanceof Player direct) {
            return direct;
        }
        if (event.getDamager() instanceof Projectile projectile
                && projectile.getShooter() instanceof Player shooter) {
            return shooter;
        }
        return null;
    }

    private boolean isFire(EntityDamageEvent.DamageCause cause) {
        return switch (cause) {
            case FIRE, FIRE_TICK, LAVA, HOT_FLOOR -> true;
            default -> false;
        };
    }

    private void end(Player player) {
        if (protectedUntil.remove(player.getUniqueId()) == null) {
            return;
        }
        if (absorptionLevel > 0) {
            player.removePotionEffect(PotionEffectType.ABSORPTION);
        }
        plugin.messages().send(player, "arrival-protection-ended");
    }

    public boolean isProtected(UUID player) {
        Long until = protectedUntil.get(player);
        return until != null && System.currentTimeMillis() < until;
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        protectedUntil.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        protectedUntil.remove(event.getEntity().getUniqueId());
    }
}
