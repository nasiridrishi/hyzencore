package com.hyzensmp.core.module.coins;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.coins.CoinSettings.Tier;
import com.hyzensmp.core.module.staff.StaffModule;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import io.papermc.paper.event.player.PlayerArmSwingEvent;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Input;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** HC2: coins accrue every second at the rate of the best activity tier the rolling window supports. */
final class Earnings implements Listener {

    private static final long TICK_MS = 1000;
    // A lag spike or a stalled timer must not pay out the gap as if the player had been active.
    private static final long MAX_GAP_MS = 5000;
    private static final long LOAD_RETRY_MS = 30_000;
    private static final float LOOK_DEGREES = 2.0f;

    private final HyzenCore plugin;
    private final CoinsModule coins;
    private final Map<UUID, Activity> states = new ConcurrentHashMap<>();
    // An autoclicker penalty outlives a relog, or rejoining would clear it.
    private final Map<UUID, Long> penalties = new ConcurrentHashMap<>();
    private CompletableFuture<?> tail = CompletableFuture.completedFuture(null);
    private long lastSave = System.currentTimeMillis();

    Earnings(HyzenCore plugin, CoinsModule coins) {
        this.plugin = plugin;
        this.coins = coins;
    }

    void start() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        for (Player online : Bukkit.getOnlinePlayers()) {
            states.put(online.getUniqueId(), new Activity(System.currentTimeMillis()));
        }
        Schedulers.globalTimer(plugin, this::tickAll, 20L, 20L);
    }

    void stop() {
        try {
            tail.get(3, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // A write still running is either committed or rolled back; saved() covers the rolled-back case.
        }
        Map<UUID, Double> progress = new HashMap<>();
        states.forEach((id, state) -> {
            if (state.loaded) {
                progress.put(id, state.saved());
            }
        });
        states.clear();
        if (progress.isEmpty()) {
            return;
        }
        try {
            coins.store().saveProgressNow(progress);
        } catch (Exception failed) {
            plugin.getLogger().warning("Coins: could not save " + progress.size() + " player(s)' coin progress on shutdown: " + failed.getMessage());
        }
    }

    Activity state(UUID player) {
        return states.get(player);
    }

    // --- join / quit ---

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        long now = System.currentTimeMillis();
        Activity state = new Activity(now);
        Long penalty = penalties.remove(id);
        if (penalty != null && penalty > now) {
            state.flagUntil(penalty);
        }
        states.put(id, state);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        Activity state = states.remove(id);
        long now = System.currentTimeMillis();
        penalties.values().removeIf(until -> until <= now);
        if (state != null && state.flagged(now)) {
            penalties.put(id, state.flaggedUntil());
        }
        if (state != null && state.loaded) {
            // Queued, so a quick rejoin's load reads this rather than the value before it.
            queue(() -> coins.store().saveProgress(Map.of(id, state.saved())));
        }
    }

    // --- signals ---

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        Player player = event.getPlayer();
        Activity state = states.get(player.getUniqueId());
        if (state == null || !counts(player)) {
            return;
        }
        Location from = event.getFrom();
        Location to = event.getTo();
        long now = System.currentTimeMillis();
        float yaw = Math.abs(Location.normalizeYaw(to.getYaw() - from.getYaw()));
        if (yaw + Math.abs(to.getPitch() - from.getPitch()) >= LOOK_DEGREES) {
            state.looked(now);
        }
        if (from.getBlockX() == to.getBlockX() && from.getBlockZ() == to.getBlockZ()) {
            return;
        }
        if (selfPropelled(player, coins.settings())) {
            state.walkedInto(to, now);
        }
    }

    /** Vehicles, flight, water streams and anything moving a player who is not pressing a key do not count. */
    private static boolean selfPropelled(Player player, CoinSettings s) {
        if (player.isInsideVehicle() || player.isFlying() || (player.isInWater() && !player.isSwimming())) {
            return false;
        }
        if (!s.movingRequireInput() || player.isGliding()) {
            return true;
        }
        Input input = player.getCurrentInput();
        return input.isForward() || input.isBackward() || input.isLeft() || input.isRight();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        touched(event.getPlayer(), event.getBlock().getLocation());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        touched(event.getPlayer(), event.getBlockPlaced().getLocation());
    }

    private void touched(Player player, Location block) {
        Activity state = states.get(player.getUniqueId());
        if (state != null && counts(player)) {
            state.touchedBlock(block, System.currentTimeMillis());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent event) {
        Player attacker = attacker(event.getDamager());
        Entity victim = event.getEntity();
        if (attacker == null || victim == attacker || !(victim instanceof Mob || victim instanceof Player)
                || event.getFinalDamage() <= 0) {
            return;
        }
        Activity state = states.get(attacker.getUniqueId());
        if (state != null && counts(attacker)) {
            state.hit(attacker.getLocation(), System.currentTimeMillis());
        }
    }

    private static Player attacker(Entity damager) {
        if (damager instanceof Player player) {
            return player;
        }
        return damager instanceof Projectile projectile && projectile.getShooter() instanceof Player shooter ? shooter : null;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onSwing(PlayerArmSwingEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        Player player = event.getPlayer();
        Activity state = states.get(player.getUniqueId());
        if (state == null) {
            return;
        }
        long now = System.currentTimeMillis();
        boolean already = state.flagged(now);
        CoinSettings s = coins.settings();
        if (state.swung(Bukkit.getCurrentTick(), now, player.getYaw(), player.getPitch(), s) && !already) {
            plugin.getLogger().info("Coins: " + player.getName() + " is clicking at a fixed rhythm (autoclicker?), so earns at the AFK rate for "
                    + s.clickPenaltySeconds() + "s.");
        }
    }

    private static boolean counts(Player player) {
        return player.getGameMode() == GameMode.SURVIVAL || player.getGameMode() == GameMode.ADVENTURE;
    }

    // --- accrual ---

    private void tickAll() {
        long now = System.currentTimeMillis();
        CoinSettings s = coins.settings();
        Set<UUID> seconds = s.onePerIp() ? secondAccounts(s) : Set.of();
        for (Player player : Bukkit.getOnlinePlayers()) {
            boolean second = seconds.contains(player.getUniqueId());
            Schedulers.entity(plugin, player, () -> accrue(player, now, s, second), () -> { });
        }
        if (now - lastSave >= s.saveSeconds() * 1000L) {
            lastSave = now;
            saveAll();
        }
    }

    /** Every account sharing an address with one that joined earlier. Non-earners do not hold the slot. */
    private Set<UUID> secondAccounts(CoinSettings s) {
        List<Player> online = new ArrayList<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (states.containsKey(player.getUniqueId()) && player.getAddress() != null && !hidden(player, s)) {
                online.add(player);
            }
        }
        online.sort(Comparator.comparingLong(player -> {
            Activity state = states.get(player.getUniqueId());
            return state == null ? Long.MAX_VALUE : state.joinedAt;
        }));
        Set<String> seen = new HashSet<>();
        Set<UUID> out = new HashSet<>();
        for (Player player : online) {
            InetSocketAddress address = player.getAddress();
            String ip = address.getAddress() == null ? address.getHostString() : address.getAddress().getHostAddress();
            if (!seen.add(ip)) {
                out.add(player.getUniqueId());
            }
        }
        return out;
    }

    private boolean hidden(Player player, CoinSettings s) {
        return !s.earnWhileVanished() && plugin.modules().get("staff") instanceof StaffModule staff
                && staff.isVanished(player.getUniqueId());
    }

    private void accrue(Player player, long now, CoinSettings s, boolean secondAccount) {
        UUID id = player.getUniqueId();
        Activity state = states.get(id);
        if (state == null) {
            return;
        }
        if (!state.loaded && !state.loading && now >= state.retryLoadAt) {
            load(player, state);
        }
        if (state.pendingFailed) {
            state.progress += state.pending;
            state.pending = 0;
            state.pendingFailed = false;
        }
        long elapsed = Math.min(now - state.lastAccrual, MAX_GAP_MS);
        state.lastAccrual = now;
        Tier tier;
        if (hidden(player, s)) {
            tier = Tier.NONE;
            state.blockedBy = "vanished";
        } else if (secondAccount) {
            tier = Tier.NONE;
            state.blockedBy = "ip";
        } else {
            tier = state.classify(now, s);
            state.blockedBy = "";
        }
        state.tier = tier;
        if (tier == Tier.NONE || elapsed <= 0) {
            return;
        }
        state.progress += elapsed / 1000.0 / s.seconds(tier);
        if (state.loaded && state.pending == 0 && state.progress >= 1) {
            award(player, state, tier, s);
        }
    }

    private void award(Player player, Activity state, Tier tier, CoinSettings s) {
        UUID id = player.getUniqueId();
        long earned = (long) Math.floor(state.progress);
        state.progress -= earned;
        state.pending = earned;
        double left = state.progress;
        // Handled inside the queued future, so a quit save queued behind it already sees a failure.
        queue(() -> coins.store().earn(id, earned, tier.name(), left).whenComplete((balance, error) -> {
            if (error != null) {
                plugin.getLogger().warning("Coins: could not pay " + earned + " earned coin(s) to " + player.getName()
                        + "; kept as progress to retry: " + error.getMessage());
                state.pendingFailed = true;
                return;
            }
            state.pending = 0;
            coins.cache(id, balance);
            if (s.notifyEarn()) {
                Schedulers.entity(plugin, player, () -> plugin.messages().send(player, "coins-earned",
                        Messages.placeholder("amount", coins.format(earned)),
                        Placeholder.component("tier", plugin.messages().render(tierKey(tier))),
                        Messages.placeholder("balance", coins.format(balance))), () -> { });
            }
        }));
    }

    private void load(Player player, Activity state) {
        UUID id = player.getUniqueId();
        state.loading = true;
        queue(() -> coins.store().progress(id)).whenComplete((stored, error) -> {
            boolean scheduled = Schedulers.entity(plugin, player, () -> {
                state.loading = false;
                if (states.get(id) != state) {
                    return;
                }
                if (error != null) {
                    state.retryLoadAt = System.currentTimeMillis() + LOAD_RETRY_MS;
                    plugin.getLogger().warning("Coins: could not load " + player.getName() + "'s coin progress, retrying: " + error.getMessage());
                    return;
                }
                state.progress += stored;
                state.loaded = true;
            }, () -> { });
            if (!scheduled) {
                state.loading = false;
            }
        });
    }

    private void saveAll() {
        Map<UUID, Activity> loaded = new HashMap<>();
        states.forEach((id, state) -> {
            if (state.loaded) {
                loaded.put(id, state);
            }
        });
        if (loaded.isEmpty()) {
            return;
        }
        queue(() -> {
            Map<UUID, Double> progress = new HashMap<>();
            loaded.forEach((id, state) -> progress.put(id, state.saved()));
            return coins.store().saveProgress(progress);
        }).whenComplete((ignored, error) -> {
            if (error != null) {
                plugin.getLogger().warning("Coins: could not save coin progress: " + error.getMessage());
            }
        });
    }

    /** Progress reads and writes run in order, so a save always lands before a later load of the same player. */
    private synchronized <T> CompletableFuture<T> queue(Supplier<CompletableFuture<T>> work) {
        CompletableFuture<T> next = tail.handle((ignored, error) -> null).thenCompose(ignored -> work.get());
        tail = next;
        return next;
    }

    // --- display ---

    /** "45s", "8m", "1h 5m". */
    static String duration(long seconds) {
        if (seconds < 60) {
            return Math.max(0, seconds) + "s";
        }
        long minutes = (seconds + 59) / 60;
        return minutes < 60 ? minutes + "m" : minutes / 60 + "h" + (minutes % 60 == 0 ? "" : " " + minutes % 60 + "m");
    }

    static String tierKey(Tier tier) {
        return "coins-tier-" + tier.name().toLowerCase(Locale.ROOT);
    }

    /** Seconds until the next coin at the current tier, or -1 when not earning. */
    long secondsToNext(UUID player, CoinSettings s) {
        Activity state = states.get(player);
        if (state == null || state.tier == Tier.NONE) {
            return -1;
        }
        return (long) Math.ceil(Math.max(0, 1 - state.progress) * s.seconds(state.tier));
    }
}
