package com.hyzensmp.core.module.crates;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.module.economy.EconomyModule;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.module.staff.StaffModule;
import com.hyzensmp.core.settings.Setting;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.potion.PotionEffectType;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/** Crates ({@code S16}): keys bought with money, each opening one cosmetic. Cosmetics only, never power. */
public final class CratesModule implements Module, Listener {

    private static final long TRAIL_PERIOD_TICKS = 2;
    private static final long CLICK_GAP_MILLIS = 750;

    private final Set<UUID> busy = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> lastAction = new ConcurrentHashMap<>();
    private final Map<UUID, ScheduledTask> trails = new ConcurrentHashMap<>();

    private HyzenCore plugin;
    private EconomyService economy;
    private CrateRepository repository;
    private volatile FileConfiguration catalogueFrom;
    private volatile Catalogue catalogue;

    @Override
    public String id() {
        return "crates";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        new CratesCommand(plugin, this).register("crates");
        new CosmeticsCommand(plugin, this).register("cosmetics");
        if (plugin.database() == null) {
            plugin.getLogger().warning("Crates inactive: they need storage.type: postgres.");
            return;
        }
        if (!(plugin.modules().get("economy") instanceof EconomyModule economyModule)
                || !economyModule.economy().transactional()) {
            plugin.getLogger().warning("Crates inactive: the economy module is not active on Postgres.");
            return;
        }
        this.economy = economyModule.economy();
        this.repository = new CrateRepository(plugin.database());
        if (catalogue().empty()) {
            plugin.getLogger().warning("Crates inactive: modules.crates lists no cosmetics, so keys cannot be bought or opened.");
        }
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        for (Player online : plugin.getServer().getOnlinePlayers()) {
            Schedulers.entity(plugin, online, () -> startTrail(online), () -> { });
        }
    }

    @Override
    public void onDisable(HyzenCore plugin) {
        trails.values().forEach(ScheduledTask::cancel);
        trails.clear();
    }

    boolean available() {
        return repository != null;
    }

    CrateRepository repository() {
        return repository;
    }

    EconomyService economy() {
        return economy;
    }

    HyzenCore plugin() {
        return plugin;
    }

    Catalogue catalogue() {
        FileConfiguration config = plugin.getConfig();
        if (config != catalogueFrom) {
            catalogue = Catalogue.from(config.getConfigurationSection("modules.crates"), plugin.getLogger());
            catalogueFrom = config;
        }
        return catalogue;
    }

    BigDecimal keyPrice() {
        return BigDecimal.valueOf(Math.max(0.01, plugin.getConfig().getDouble("modules.crates.key-price", 5000)))
                .setScale(EconomyService.SCALE, RoundingMode.HALF_UP);
    }

    int refundPercent() {
        return Math.max(0, Math.min(100, plugin.getConfig().getInt("modules.crates.duplicate-refund-percent", 25)));
    }

    String title(String key, String fallback) {
        return plugin.getConfig().getString("modules.crates." + key, fallback);
    }

    /** One crate action at a time (a buy and an open lock two rows in opposite order), and a double-click is not a second buy. */
    boolean acquire(UUID player) {
        long now = System.currentTimeMillis();
        Long last = lastAction.get(player);
        if (last != null && now - last < CLICK_GAP_MILLIS || !busy.add(player)) {
            return false;
        }
        lastAction.put(player, now);
        return true;
    }

    void release(UUID player) {
        busy.remove(player);
    }

    /** The equipped tag plus a space, or nothing. Safe from the async chat thread. */
    public Component chatTag(UUID player) {
        Catalogue.Cosmetic tag = catalogue().get(plugin.settings().get(player, Setting.COSMETIC_TAG), Catalogue.Kind.TAG);
        return tag == null ? Component.empty() : tag.tag().append(Component.space());
    }

    void equip(Player player, Catalogue.Cosmetic cosmetic, boolean on) {
        Setting setting = cosmetic.kind() == Catalogue.Kind.TAG ? Setting.COSMETIC_TAG : Setting.COSMETIC_TRAIL;
        plugin.settings().set(player, setting, on ? cosmetic.id() : "");
        if (cosmetic.kind() == Catalogue.Kind.TRAIL && on) {
            startTrail(player);
        }
    }

    void announce(Player player, Catalogue.Cosmetic cosmetic, CrateRepository.Opened opened) {
        if (opened.duplicate()) {
            plugin.messages().send(player, opened.refund().signum() > 0 ? "crates-duplicate" : "crates-duplicate-free",
                    Messages.placeholder("cosmetic", cosmetic.name()),
                    Messages.placeholder("tier", cosmetic.tier().label()),
                    Messages.placeholder("refund", economy.format(opened.refund())));
            return;
        }
        plugin.messages().send(player, "crates-won",
                Messages.placeholder("cosmetic", cosmetic.name()),
                Messages.placeholder("tier", cosmetic.tier().label()),
                Messages.placeholder("kind", cosmetic.kind() == Catalogue.Kind.TAG ? "chat tag" : "trail"));
        if (cosmetic.tier().id().equalsIgnoreCase(plugin.getConfig().getString("modules.crates.announce-tier", "legendary"))) {
            String name = player.getName();
            Schedulers.global(plugin, () -> plugin.getServer().broadcast(plugin.messages().render("crates-announce",
                    Messages.placeholder("player", name),
                    Messages.placeholder("cosmetic", cosmetic.name()),
                    Messages.placeholder("tier", cosmetic.tier().label()))));
        }
        completed(player, opened.returned());
    }

    /** Sent after the cosmetic line, so the player reads what they won before why money came back. */
    void completed(Player player, CrateRepository.Returned returned) {
        if (returned.keys() > 0) {
            plugin.messages().send(player, "crates-complete-returned",
                    Messages.placeholder("keys", String.valueOf(returned.keys())),
                    Messages.placeholder("amount", economy.format(returned.amount())));
        }
    }

    CompletableFuture<CrateRepository.Opened> open(Player player, Catalogue.Cosmetic rolled) {
        return repository.open(player.getUniqueId(), rolled.id(), refundPercent(), catalogue().ids(), economy)
                .thenApply(opened -> {
                    if (opened.outcome() == CrateRepository.Outcome.OK) {
                        plugin.getLogger().info(player.getName() + " opened a crate key: " + rolled.id()
                                + (opened.duplicate() ? " (duplicate, refunded " + opened.refund().toPlainString() + ")" : ""));
                    }
                    if (opened.returned().keys() > 0) {
                        plugin.getLogger().info(player.getName() + " owns every cosmetic; returned " + opened.returned().amount().toPlainString()
                                + " for " + opened.returned().keys() + " unopened bought key(s).");
                    }
                    if (opened.refund().signum() > 0 || opened.returned().amount().signum() > 0) {
                        economy.refresh(player.getUniqueId());
                    }
                    return opened;
                });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        startTrail(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        ScheduledTask task = trails.remove(event.getPlayer().getUniqueId());
        if (task != null) {
            task.cancel();
        }
        lastAction.remove(event.getPlayer().getUniqueId());
    }

    /** Runs on the player's own thread, so it never reads another region's world. */
    private void startTrail(Player player) {
        UUID uuid = player.getUniqueId();
        if (trails.containsKey(uuid) || trail(uuid) == null) {
            return;
        }
        double[] last = {Double.NaN, 0, 0};
        ScheduledTask task = player.getScheduler().runAtFixedRate(plugin, running -> {
            Catalogue.Cosmetic trail = trail(uuid);
            if (trail == null || !player.isOnline()) {
                running.cancel();
                trails.remove(uuid, running);
                return;
            }
            Location at = player.getLocation();
            double dx = at.getX() - last[0];
            double dz = at.getZ() - last[2];
            double dy = at.getY() - last[1];
            boolean moved = !Double.isNaN(last[0]) && dx * dx + dy * dy + dz * dz > 0.0025;
            last[0] = at.getX();
            last[1] = at.getY();
            last[2] = at.getZ();
            if (moved && visible(player)) {
                player.getWorld().spawnParticle(trail.particle(), at.add(0, 0.1, 0), trail.count(), 0.15, 0.02, 0.15, 0);
            }
        }, () -> trails.remove(uuid), TRAIL_PERIOD_TICKS, TRAIL_PERIOD_TICKS);
        if (task != null) {
            trails.put(uuid, task);
        }
    }

    private Catalogue.Cosmetic trail(UUID player) {
        return catalogue().get(plugin.settings().get(player, Setting.COSMETIC_TRAIL), Catalogue.Kind.TRAIL);
    }

    /** No trail on anyone who should not be seen: a free tell on an invisible player would be power. */
    private boolean visible(Player player) {
        if (player.getGameMode() == GameMode.SPECTATOR || player.hasPotionEffect(PotionEffectType.INVISIBILITY)
                || player.isInvisible()) {
            return false;
        }
        return !(plugin.modules().get("staff") instanceof StaffModule staff && staff.isVanished(player.getUniqueId()));
    }
}
