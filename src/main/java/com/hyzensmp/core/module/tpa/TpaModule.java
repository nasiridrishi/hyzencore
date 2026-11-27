package com.hyzensmp.core.module.tpa;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.settings.Setting;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import com.hyzensmp.core.util.Teleports;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Teleport-ask requests. Requests are ephemeral (in memory, with an expiry); only the per-player
 * "accepting requests" preference is persisted.
 *
 * <p>Folia correctness: an accept moves one player to another player's location. We read the
 * anchor's position on the anchor's own entity scheduler, then move the mover on the mover's entity
 * scheduler. Neither player is touched from an unrelated region thread.
 */
public final class TpaModule implements Module, Listener {

    private static final String NAMESPACE = "tpa";

    private final HyzenCore plugin;
    // target -> (requester -> request)
    private final Map<UUID, Map<UUID, TpaRequest>> incoming = new ConcurrentHashMap<>();
    private long expiryMillis = 60_000L;

    public TpaModule(HyzenCore plugin) {
        this.plugin = plugin;
    }

    @Override
    public String id() {
        return "tpa";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.expiryMillis = Math.max(5, plugin.getConfig().getInt("modules.tpa.expiry-seconds", 60)) * 1000L;

        plugin.getServer().getPluginManager().registerEvents(this, plugin);

        new TpaCommand(plugin, this).register("tpa");
        new TpaHereCommand(plugin, this).register("tpahere");
        new TpaAcceptCommand(plugin, this).register("tpaccept");
        new TpaDenyCommand(plugin, this).register("tpdeny");
        new TpToggleCommand(plugin, this).register("tptoggle");

        // Prune expired requests every 10 seconds on the global region thread.
        Schedulers.globalTimer(plugin, this::prune, 200L, 200L);
    }

    /** Carries an old /tptoggle "off" (kept in the document store before #74) into both new settings, once. */
    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        if (plugin.settings().isSet(uuid, Setting.TPA) || plugin.settings().isSet(uuid, Setting.TPAHERE)) {
            return;
        }
        plugin.storage().load(NAMESPACE, uuid.toString())
                .thenAccept(config -> {
                    if (!config.getBoolean("accepting", true)) {
                        plugin.settings().set(player, Setting.TPA, false);
                        plugin.settings().set(player, Setting.TPAHERE, false);
                    }
                })
                .exceptionally(error -> null);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        incoming.remove(uuid);
        // Drop any requests this player sent to others.
        for (Map<UUID, TpaRequest> byRequester : incoming.values()) {
            byRequester.remove(uuid);
        }
    }

    private void prune() {
        long now = System.currentTimeMillis();
        for (Map<UUID, TpaRequest> byRequester : incoming.values()) {
            byRequester.values().removeIf(request -> request.isExpired(now));
        }
    }

    // --- preferences ---

    public boolean isAccepting(UUID uuid, TpaRequest.Type type) {
        return plugin.settings().enabled(uuid, type == TpaRequest.Type.TO ? Setting.TPA : Setting.TPAHERE);
    }

    /** /tptoggle predates the split: anything on turns both off, otherwise both on. */
    public boolean toggleAccepting(Player player) {
        UUID uuid = player.getUniqueId();
        boolean next = !(plugin.settings().enabled(uuid, Setting.TPA) || plugin.settings().enabled(uuid, Setting.TPAHERE));
        plugin.settings().set(player, Setting.TPA, next);
        plugin.settings().set(player, Setting.TPAHERE, next);
        return next;
    }

    // --- requests ---

    /** Create/refresh a request. Returns false if an identical, still-valid request already exists. */
    public void createRequest(Player requester, Player target, TpaRequest.Type type) {
        long expiresAt = System.currentTimeMillis() + expiryMillis;
        incoming.computeIfAbsent(target.getUniqueId(), k -> new ConcurrentHashMap<>())
                .put(requester.getUniqueId(), new TpaRequest(requester.getUniqueId(), target.getUniqueId(), type, expiresAt));
    }

    /** Remove and return a specific pending request for {@code target} from {@code requester}, if valid. */
    public TpaRequest take(UUID target, UUID requester) {
        Map<UUID, TpaRequest> byRequester = incoming.get(target);
        if (byRequester == null) {
            return null;
        }
        TpaRequest request = byRequester.remove(requester);
        return (request != null && !request.isExpired(System.currentTimeMillis())) ? request : null;
    }

    /** Remove and return the most recent valid request for {@code target}. */
    public TpaRequest takeLatest(UUID target) {
        Map<UUID, TpaRequest> byRequester = incoming.get(target);
        if (byRequester == null || byRequester.isEmpty()) {
            return null;
        }
        long now = System.currentTimeMillis();
        TpaRequest best = null;
        for (TpaRequest request : byRequester.values()) {
            if (!request.isExpired(now) && (best == null || request.expiresAt() > best.expiresAt())) {
                best = request;
            }
        }
        if (best != null) {
            byRequester.remove(best.requester());
        }
        return best;
    }

    public long expirySeconds() {
        return expiryMillis / 1000L;
    }

    /**
     * Execute a taken request. Reads the anchor's location on its thread, then teleports the mover
     * on the mover's thread. Both players must still be online; the teleport gate (combat tag) is
     * checked against the mover.
     */
    public void execute(TpaRequest request) {
        Player requester = Bukkit.getPlayer(request.requester());
        Player target = Bukkit.getPlayer(request.target());
        if (requester == null || target == null) {
            Player present = requester != null ? requester : target;
            if (present != null) {
                plugin.messages().send(present, "tpa-other-offline");
            }
            return;
        }

        boolean toTarget = request.type() == TpaRequest.Type.TO;
        Player mover = toTarget ? requester : target;
        Player anchor = toTarget ? target : requester;

        anchor.getScheduler().run(plugin, anchorTask -> {
            Location destination = anchor.getLocation();
            mover.getScheduler().run(plugin, moverTask -> {
                if (!plugin.canTeleport(mover)) {
                    plugin.messages().send(mover, "cannot-teleport-now");
                    plugin.messages().send(anchor, "tpa-cancelled");
                    return;
                }
                Teleports.to(mover, destination).whenComplete((success, error) -> {
                    boolean ok = error == null && Boolean.TRUE.equals(success);
                    if (ok) {
                        plugin.messages().send(mover, "tpa-teleported");
                        plugin.messages().send(anchor, "tpa-completed",
                                Messages.placeholder("player", mover.getName()));
                    } else {
                        plugin.messages().send(mover, "teleport-failed");
                    }
                });
            }, () -> plugin.messages().send(anchor, "tpa-other-offline"));
        }, () -> plugin.messages().send(mover, "tpa-other-offline"));
    }
}
