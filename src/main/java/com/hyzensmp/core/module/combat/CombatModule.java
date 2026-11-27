package com.hyzensmp.core.module.combat;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityToggleGlideEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.projectiles.ProjectileSource;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Combat tag ({@code S11}). PvP tags both fighters for a short window; while tagged you cannot
 * teleport (commands or programmatic), ender-pearl away, take off on an elytra or walk into a
 * PvP-denied region, and logging out kills you and drops your gear.
 *
 * <p>Being tagged inside a safe zone is not possible in the first place: with {@code ignoreCancelled}
 * the PvP that WorldGuard denies there never reaches {@link #onDamage}. The entry block exists for
 * the other direction, a fight started outside and then fled into a safe zone.
 */
public final class CombatModule implements Module, Listener {

    private static final long NOTICE_COOLDOWN_MILLIS = 2000L;
    private static final double ESCAPE_DISTANCE = 16.0;

    private final Map<UUID, Long> taggedUntil = new ConcurrentHashMap<>();
    private final Map<UUID, Long> fallGrace = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastNotice = new ConcurrentHashMap<>();
    private final Set<UUID> forgiven = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Hit> lastHit = new ConcurrentHashMap<>();

    private record Hit(UUID attacker, long at) { }

    private HyzenCore plugin;
    private long tagMillis;
    private boolean punishCombatLog;
    private boolean broadcastCombatLog;
    private Set<String> blockedCommands;
    private boolean blockElytra;
    private long landingGraceMillis;
    private boolean blockSafezoneEntry;
    private PvpZones zones = PvpZones.NONE;

    @Override
    public String id() {
        return "combat";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        this.tagMillis = Math.max(1, plugin.getConfig().getInt("modules.combat.tag-duration-seconds", 15)) * 1000L;
        this.punishCombatLog = plugin.getConfig().getBoolean("modules.combat.punish-combat-log", true);
        this.broadcastCombatLog = plugin.getConfig().getBoolean("modules.combat.broadcast-combat-log", true);
        this.blockElytra = plugin.getConfig().getBoolean("modules.combat.block-elytra", true);
        this.landingGraceMillis =
                Math.max(0, plugin.getConfig().getInt("modules.combat.elytra-landing-grace-seconds", 15)) * 1000L;
        this.blockSafezoneEntry = plugin.getConfig().getBoolean("modules.combat.block-safezone-entry", true);
        this.blockedCommands = new HashSet<>();
        for (String cmd : plugin.getConfig().getStringList("modules.combat.blocked-commands")) {
            blockedCommands.add(cmd.toLowerCase());
        }
        if (blockSafezoneEntry) {
            this.zones = PvpZones.create(plugin);
        }

        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.setCombatGuard(player -> bypass(player) || !isTagged(player.getUniqueId()));

        // Action-bar countdown + expiry sweep, every 0.5s on the global region thread.
        Schedulers.globalTimer(plugin, this::tick, 10L, 10L);
        plugin.getLogger().info("Combat tag active (" + (tagMillis / 1000) + "s); teleport guard installed"
                + (blockElytra ? ", elytra blocked" : "")
                + (zonesActive() ? ", safe-zone entry blocked via WorldGuard" : "") + ".");
        if (blockSafezoneEntry && !zonesActive()) {
            plugin.getLogger().warning("Combat safe-zone entry is enabled but WorldGuard is unavailable; "
                    + "a tagged player can still flee into a PvP-denied region.");
        }
    }

    @Override
    public void onDisable(HyzenCore plugin) {
        plugin.setCombatGuard(null);
        taggedUntil.clear();
        fallGrace.clear();
        lastNotice.clear();
        forgiven.clear();
        lastHit.clear();
    }

    // --- state ---

    /** The player's next quit is a staff kick, not a combat log: no death, drop or broadcast. */
    public void forgive(UUID uuid) {
        forgiven.add(uuid);
        taggedUntil.remove(uuid);
    }

    /** Who last hit {@code victim} within the tag window; kept through a combat log, where getKiller() is often gone. */
    public UUID lastAttacker(UUID victim) {
        Hit hit = lastHit.get(victim);
        return hit != null && System.currentTimeMillis() - hit.at() < tagMillis ? hit.attacker() : null;
    }

    public boolean isTagged(UUID uuid) {
        Long until = taggedUntil.get(uuid);
        return until != null && System.currentTimeMillis() < until;
    }

    private boolean bypass(Player player) {
        return player.hasPermission("hyzen.combat.bypass");
    }

    private boolean zonesActive() {
        return zones != PvpZones.NONE;
    }

    private void tag(Player player) {
        if (bypass(player)) {
            return;
        }
        boolean wasTagged = isTagged(player.getUniqueId());
        taggedUntil.put(player.getUniqueId(), System.currentTimeMillis() + tagMillis);
        if (!wasTagged) {
            plugin.messages().send(player, "combat-tagged",
                    Messages.placeholder("seconds", String.valueOf(tagMillis / 1000)));
            // Only on the transition: every later hit refreshes the tag, and by then any glide is
            // already stopped and onToggleGlide refuses a new one.
            if (blockElytra) {
                stopGliding(player);
            }
        }
    }

    /** Rate-limited so a held jump key or a walk along a region edge cannot flood chat. */
    private void notice(Player player, String key) {
        long now = System.currentTimeMillis();
        Long last = lastNotice.get(player.getUniqueId());
        if (last != null && now - last < NOTICE_COOLDOWN_MILLIS) {
            return;
        }
        lastNotice.put(player.getUniqueId(), now);
        plugin.messages().send(player, key);
    }

    // --- tagging ---

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim)) {
            return;
        }
        Player attacker = attackerOf(event);
        if (attacker == null || attacker.equals(victim)) {
            return;
        }
        lastHit.put(victim.getUniqueId(), new Hit(attacker.getUniqueId(), System.currentTimeMillis()));
        tag(victim);
        tag(attacker);
    }

    private Player attackerOf(EntityDamageByEntityEvent event) {
        if (event.getDamager() instanceof Player direct) {
            return direct;
        }
        if (event.getDamager() instanceof Projectile projectile
                && projectile.getShooter() instanceof Player shooter) {
            return shooter;
        }
        return null;
    }

    // --- blocking while tagged ---

    @EventHandler(ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        if (!isTagged(player.getUniqueId()) || bypass(player)) {
            return;
        }
        String message = event.getMessage();
        int space = message.indexOf(' ');
        String root = (space == -1 ? message.substring(1) : message.substring(1, space)).toLowerCase();
        // Bukkit registers every command as plugin:name too, which would otherwise walk past the list.
        int namespace = root.indexOf(':');
        if (namespace >= 0) {
            root = root.substring(namespace + 1);
        }
        if (blockedCommands.contains(root)) {
            event.setCancelled(true);
            plugin.messages().send(player, "combat-blocked-command");
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPearl(ProjectileLaunchEvent event) {
        if (!(event.getEntity() instanceof EnderPearl pearl)) {
            return;
        }
        ProjectileSource source = pearl.getShooter();
        if (source instanceof Player player && isTagged(player.getUniqueId()) && !bypass(player)) {
            event.setCancelled(true);
            plugin.messages().send(player, "combat-pearl-blocked");
        }
    }

    // --- elytra ---

    @EventHandler(ignoreCancelled = true)
    public void onToggleGlide(EntityToggleGlideEvent event) {
        if (!blockElytra || !event.isGliding() || !(event.getEntity() instanceof Player player)) {
            return;
        }
        if (!isTagged(player.getUniqueId()) || bypass(player)) {
            return;
        }
        event.setCancelled(true);
        // Cancelling alone leaves the client believing it is gliding until the server says otherwise.
        Schedulers.entity(plugin, player, () -> player.setGliding(false), () -> { });
        notice(player, "combat-elytra-blocked");
    }

    /**
     * End a glide already in progress, since {@link EntityToggleGlideEvent} only fires on the
     * transition and a player hit mid-flight would otherwise keep going. The landing is made free so
     * that being caught in the air is not an automatic death.
     */
    private void stopGliding(Player player) {
        Schedulers.entity(plugin, player, () -> {
            if (!player.isGliding()) {
                return;
            }
            player.setGliding(false);
            fallGrace.put(player.getUniqueId(), System.currentTimeMillis() + landingGraceMillis);
            notice(player, "combat-elytra-blocked");
        }, () -> { });
    }

    @EventHandler(ignoreCancelled = true)
    public void onFallDamage(EntityDamageEvent event) {
        if (event.getCause() != EntityDamageEvent.DamageCause.FALL
                || !(event.getEntity() instanceof Player player)) {
            return;
        }
        // Consumed whether or not it had expired, so the grace is one landing and cannot be banked.
        Long until = fallGrace.remove(player.getUniqueId());
        if (until != null && System.currentTimeMillis() < until) {
            event.setCancelled(true);
        }
    }

    // --- safe zones ---

    @EventHandler(ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        if (!zonesActive() || taggedUntil.isEmpty()) {
            return;
        }
        Location from = event.getFrom();
        Location to = event.getTo();
        if (from.getBlockX() == to.getBlockX() && from.getBlockY() == to.getBlockY()
                && from.getBlockZ() == to.getBlockZ()) {
            return;
        }
        Player player = event.getPlayer();
        if (!isTagged(player.getUniqueId()) || bypass(player)) {
            return;
        }
        if (crossesIntoSafeZone(from, to)) {
            event.setCancelled(true);
            notice(player, "combat-safezone-blocked");
        }
    }

    /**
     * Only causes the player drives themselves; chorus fruit arrives as {@code CONSUMABLE_EFFECT}
     * since 1.21.5. {@code PLUGIN} is deliberately excluded: our own teleports are already gated by
     * {@code canTeleport}, and the spawn module's void rescue is a PLUGIN teleport into what is a
     * PvP-denied world on the live box, so blocking it would leave a tagged player falling forever.
     */
    @EventHandler(ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (!zonesActive()) {
            return;
        }
        switch (event.getCause()) {
            case CONSUMABLE_EFFECT, END_GATEWAY, END_PORTAL, NETHER_PORTAL -> { }
            default -> {
                return;
            }
        }
        Player player = event.getPlayer();
        if (!isTagged(player.getUniqueId()) || bypass(player)) {
            return;
        }
        if (crossesIntoSafeZone(event.getFrom(), event.getTo())) {
            event.setCancelled(true);
            notice(player, "combat-safezone-blocked");
        }
    }

    /** Entry, not presence: a player somehow already inside a safe zone must not be frozen there. */
    private boolean crossesIntoSafeZone(Location from, Location to) {
        return zones.denies(to) && !zones.denies(from);
    }

    // --- teleport escapes ---

    /** JustRTP's world picker and a running warmup teleport without a command, so the command block misses them. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEscapeTeleport(PlayerTeleportEvent event) {
        switch (event.getCause()) {
            case PLUGIN, UNKNOWN -> { }
            default -> {
                return;
            }
        }
        Player player = event.getPlayer();
        if (!isTagged(player.getUniqueId()) || bypass(player)) {
            return;
        }
        Location from = event.getFrom();
        Location to = event.getTo();
        boolean far = from.getWorld() != to.getWorld()
                || from.distanceSquared(to) > ESCAPE_DISTANCE * ESCAPE_DISTANCE;
        if (far) {
            event.setCancelled(true);
            notice(player, "combat-teleport-blocked");
        }
    }

    /** The killer stays tagged; the victim's tag would otherwise refuse their own respawn scatter. */
    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        taggedUntil.remove(event.getEntity().getUniqueId());
        fallGrace.remove(event.getEntity().getUniqueId());
    }

    // --- logout punishment ---

    @EventHandler
    public void onRespawn(PlayerRespawnEvent event) {
        lastHit.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        forgiven.remove(event.getPlayer().getUniqueId());
        lastHit.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        fallGrace.remove(player.getUniqueId());
        lastNotice.remove(player.getUniqueId());
        if (forgiven.remove(player.getUniqueId()) || !isTagged(player.getUniqueId())) {
            taggedUntil.remove(player.getUniqueId());
            return;
        }
        taggedUntil.remove(player.getUniqueId());
        if (!punishCombatLog) {
            return;
        }
        // Quit fires on the player's own region thread, so touching their inventory/location is safe.
        Location loc = player.getLocation();
        if (loc.getWorld() != null) {
            for (ItemStack item : player.getInventory().getContents()) {
                if (item != null && !item.getType().isAir()) {
                    loc.getWorld().dropItemNaturally(loc, item);
                }
            }
        }
        player.getInventory().clear();
        player.setHealth(0.0);
        if (broadcastCombatLog) {
            plugin.getServer().broadcast(plugin.messages().render("combat-log-broadcast",
                    Messages.placeholder("player", player.getName())));
        }
    }

    // --- countdown / expiry ---

    private void tick() {
        long now = System.currentTimeMillis();
        for (Map.Entry<UUID, Long> entry : taggedUntil.entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            long remaining = entry.getValue() - now;
            if (remaining <= 0) {
                taggedUntil.remove(entry.getKey());
                if (player != null) {
                    plugin.messages().send(player, "combat-over");
                }
                continue;
            }
            if (player != null) {
                long seconds = (remaining + 999) / 1000;
                plugin.messages().actionBar(player, "combat-actionbar",
                        Messages.placeholder("seconds", String.valueOf(seconds)));
            }
        }
        fallGrace.values().removeIf(until -> until <= now);
        lastHit.values().removeIf(hit -> now - hit.at() >= tagMillis);
        lastNotice.values().removeIf(at -> now - at >= NOTICE_COOLDOWN_MILLIS);
    }
}
