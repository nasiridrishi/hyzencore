package com.hyzensmp.core.module.staff;

import com.destroystokyo.paper.event.server.PaperServerListPingEvent;
import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.module.chat.ChatModule;
import com.hyzensmp.core.module.combat.CombatModule;
import com.hyzensmp.core.module.scoreboard.ScoreboardPosition;
import com.hyzensmp.core.settings.Setting;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.event.user.UserDataRecalculateEvent;
import org.bukkit.GameMode;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockReceiveGameEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerPickupArrowEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.metadata.FixedMetadataValue;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.plugin.RegisteredServiceProvider;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Staff toolkit ({@code S3}): vanish is Bukkit visibility, so elsewhere it is just {@code viewer.canSee(target)}. */
public final class StaffModule implements Module, Listener {

    /** Staff chat, and seeing vanished players. The "is staff" check. */
    public static final String SEE = "hyzen.staff.chat";
    public static final String VANISH = "hyzen.staff.vanish";
    public static final String MODE = "hyzen.staff.mode";

    private static final String VANISHED_META = "vanished";
    private static final String BRIDGE_CHAT = "discordsrv.chat";
    private static final long FALL_GRACE_MILLIS = 10_000L;
    private static final Set<String> VANILLA_WHISPER = Set.of("minecraft:msg", "minecraft:tell", "minecraft:w");

    private final MiniMessage mini = MiniMessage.miniMessage();
    /** Vanished by /vanish; persisted in {@link Setting#VANISH}. */
    private final Set<UUID> vanished = ConcurrentHashMap.newKeySet();
    /** In staff mode, with the flight state to put back. */
    private final Map<UUID, Snapshot> staffMode = new ConcurrentHashMap<>();
    private final Set<UUID> quietQuit = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> fallGrace = new ConcurrentHashMap<>();
    private final Map<UUID, PermissionAttachment> bridgeMuted = new ConcurrentHashMap<>();

    private HyzenCore plugin;
    private String chatFormat;
    private Component tabMarker;
    private SilentContainers silentContainers;

    @Override
    public String id() {
        return "staff";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        this.chatFormat = plugin.getConfig().getString("modules.staff.chat-format",
                "<dark_aqua>[Staff]</dark_aqua> <aqua><player></aqua> <dark_gray>»</dark_gray> <white><message></white>");
        this.tabMarker = mini.deserialize(plugin.getConfig().getString("modules.staff.vanish-tab-marker", " <gray>[V]</gray>"));

        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        this.silentContainers = new SilentContainers(plugin, this::isVanished);
        plugin.getServer().getPluginManager().registerEvents(silentContainers, plugin);
        new VanishCommand(plugin, this).register("vanish");
        new StaffChatCommand(plugin, this).register("staffchat");
        new StaffModeCommand(plugin, this).register("staffmode");

        RegisteredServiceProvider<LuckPerms> provider =
                plugin.getServer().getServicesManager().getRegistration(LuckPerms.class);
        if (provider != null) {
            // A promotion or demotion changes who may see vanished staff without a relog.
            provider.getProvider().getEventBus().subscribe(plugin, UserDataRecalculateEvent.class, event -> {
                Player player = plugin.getServer().getPlayer(event.getUser().getUniqueId());
                if (player != null) {
                    Schedulers.entity(plugin, player, () -> {
                        applyViewer(player);
                        dropDemotedStaffChat(player);
                        applyBridgeGuard(player);
                    }, () -> { });
                }
            });
        }

        for (Player online : plugin.getServer().getOnlinePlayers()) {
            recover(online);
            loadVanish(online);
        }
        for (Player online : plugin.getServer().getOnlinePlayers()) {
            applyViewer(online);
            if (isVanished(online.getUniqueId())) {
                applyHidden(online);
            }
            applyBridgeGuard(online);
        }
        Schedulers.globalTimer(plugin, this::tick, 40L, 40L);
    }

    @Override
    public void onDisable(HyzenCore plugin) {
        if (silentContainers != null) {
            silentContainers.closeAll();
        }
        // No settings write: the scheduler is shut, and the stored snapshot re-applies these same values on join.
        for (Map.Entry<UUID, Snapshot> entry : staffMode.entrySet()) {
            Player player = plugin.getServer().getPlayer(entry.getKey());
            if (player != null) {
                restoreFlight(player, entry.getValue());
            }
        }
        for (Player target : plugin.getServer().getOnlinePlayers()) {
            // At shutdown everyone is about to be kicked; revealing staff first would only leak where they were.
            if (plugin.getServer().isStopping() || !isVanished(target.getUniqueId())) {
                continue;
            }
            for (Player viewer : plugin.getServer().getOnlinePlayers()) {
                viewer.showPlayer(plugin, target);
            }
            target.setSleepingIgnored(false);
            target.setCollidable(true);
        }
        // Kept through a shutdown, like the hiding: the bridge must still see vanished players leave quietly.
        if (!plugin.getServer().isStopping()) {
            for (Player online : plugin.getServer().getOnlinePlayers()) {
                clearBridgeGuard(online);
            }
        }
        staffMode.clear();
        vanished.clear();
        quietQuit.clear();
        fallGrace.clear();
    }

    // --- state other features read ---

    /** Hidden from non-staff, by /vanish or by staff mode. */
    public boolean isVanished(UUID uuid) {
        return vanished.contains(uuid) || staffMode.containsKey(uuid);
    }

    public boolean inStaffMode(UUID uuid) {
        return staffMode.containsKey(uuid);
    }

    /** Whether a player now quitting was hidden as they began to, after staff mode has already been left. */
    public boolean quittingHidden(UUID uuid) {
        return quietQuit.contains(uuid);
    }

    /** Appended to the tab name of a vanished player; only staff ever see that entry. */
    public Component tabMarker(UUID uuid) {
        return isVanished(uuid) ? tabMarker : Component.empty();
    }

    // --- vanish ---

    void toggleVanish(Player player) {
        UUID uuid = player.getUniqueId();
        if (staffMode.containsKey(uuid)) {
            plugin.messages().send(player, "vanish-in-staffmode");
            return;
        }
        boolean on = !vanished.contains(uuid);
        if (on && !plugin.canTeleport(player)) {
            plugin.messages().send(player, "vanish-in-combat");
            return;
        }
        if (on) {
            vanished.add(uuid);
        } else {
            vanished.remove(uuid);
        }
        plugin.settings().set(player, Setting.VANISH, on);
        applyHidden(player);
        plugin.messages().send(player, on ? "vanish-on" : "vanish-off");
    }

    private void loadVanish(Player player) {
        if (player.hasPermission(VANISH) && plugin.settings().enabled(player.getUniqueId(), Setting.VANISH)) {
            vanished.add(player.getUniqueId());
        } else {
            vanished.remove(player.getUniqueId());
        }
    }

    /** Show or hide {@code target} for everyone else, after its vanish state changed. */
    private void applyHidden(Player target) {
        boolean hidden = isVanished(target.getUniqueId());
        for (Player viewer : plugin.getServer().getOnlinePlayers()) {
            if (viewer.equals(target)) {
                continue;
            }
            if (hidden && !viewer.hasPermission(SEE)) {
                viewer.hidePlayer(plugin, target);
            } else {
                viewer.showPlayer(plugin, target);
            }
        }
        // Not counted towards the sleep vote, which would otherwise reveal one more player online.
        target.setSleepingIgnored(hidden);
        target.setCollidable(!hidden);
        applyBridgeGuard(target);
        if (plugin.modules().get("chat") instanceof ChatModule chat) {
            chat.restyle(target);
        }
    }

    // --- the Discord bridge ---

    /** DiscordSRV's own vanish check is this metadata, and it relays chat only with discordsrv.chat. */
    @SuppressWarnings("deprecation")
    private void applyBridgeGuard(Player player) {
        UUID uuid = player.getUniqueId();
        if (isVanished(uuid)) {
            player.setMetadata(VANISHED_META, new FixedMetadataValue(plugin, true));
        } else {
            player.removeMetadata(VANISHED_META, plugin);
        }
        boolean mute = isVanished(uuid)
                || (plugin.settings().enabled(uuid, Setting.STAFF_CHAT) && player.hasPermission(SEE));
        PermissionAttachment muted = bridgeMuted.get(uuid);
        if (mute && muted == null) {
            PermissionAttachment attachment = player.addAttachment(plugin);
            attachment.setPermission(BRIDGE_CHAT, false);
            bridgeMuted.put(uuid, attachment);
        } else if (!mute && muted != null) {
            bridgeMuted.remove(uuid);
            player.removeAttachment(muted);
        }
    }

    private void clearBridgeGuard(Player player) {
        player.removeMetadata(VANISHED_META, plugin);
        PermissionAttachment muted = bridgeMuted.remove(player.getUniqueId());
        if (muted != null) {
            player.removeAttachment(muted);
        }
    }

    /** Hide every vanished player from {@code viewer}, or show them if the viewer is staff. */
    private void applyViewer(Player viewer) {
        boolean sees = viewer.hasPermission(SEE);
        for (Player target : plugin.getServer().getOnlinePlayers()) {
            if (target.equals(viewer) || !isVanished(target.getUniqueId())) {
                continue;
            }
            if (sees) {
                viewer.showPlayer(plugin, target);
            } else {
                viewer.hidePlayer(plugin, target);
            }
        }
    }

    // --- staff chat ---

    void toggleStaffChat(Player player) {
        boolean on = plugin.settings().toggle(player, Setting.STAFF_CHAT);
        applyBridgeGuard(player);
        plugin.messages().send(player, on ? "staffchat-toggle-on" : "staffchat-toggle-off");
    }

    /** A demoted staffer's toggle is switched off and they are told, so their next line is not a surprise. */
    private void dropDemotedStaffChat(Player player) {
        if (!player.hasPermission(SEE) && plugin.settings().enabled(player.getUniqueId(), Setting.STAFF_CHAT)) {
            plugin.settings().set(player, Setting.STAFF_CHAT, false);
            plugin.messages().send(player, "staffchat-demoted");
        }
    }

    /** Delivered to holders of {@link #SEE} and the console only; never through the chat event. */
    void staffChat(CommandSender from, String body) {
        Component line = mini.deserialize(chatFormat,
                Messages.placeholder("player", from instanceof Player player ? player.getName() : "Console"),
                Placeholder.component("message", Component.text(body)));
        for (Player online : plugin.getServer().getOnlinePlayers()) {
            if (online.hasPermission(SEE)) {
                online.sendMessage(line);
            }
        }
        plugin.getServer().getConsoleSender().sendMessage(line);
    }

    /** First, and cancelling, so no later chat listener or the vanilla broadcast ever sees the line. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        Player player = event.getPlayer();
        if (!plugin.settings().enabled(player.getUniqueId(), Setting.STAFF_CHAT)) {
            return;
        }
        event.setCancelled(true);
        if (!player.hasPermission(SEE)) {
            // Demoted between the permission event and this line: hold it back rather than make it public.
            plugin.settings().set(player, Setting.STAFF_CHAT, false);
            plugin.messages().send(player, "staffchat-demoted-held");
            Schedulers.entity(plugin, player, () -> applyBridgeGuard(player), () -> { });
            return;
        }
        staffChat(player, PlainTextComponentSerializer.plainText().serialize(event.message()));
    }

    // --- staff mode ---

    void toggleStaffMode(Player player) {
        UUID uuid = player.getUniqueId();
        Snapshot before = staffMode.get(uuid);
        if (before != null) {
            leaveStaffMode(player, before);
            applyHidden(player);
            plugin.messages().send(player, "staffmode-off");
            return;
        }
        if (!plugin.canTeleport(player)) {
            plugin.messages().send(player, "staffmode-in-combat");
            return;
        }
        Snapshot snapshot = new Snapshot(player.getAllowFlight(), player.isFlying());
        plugin.settings().set(player, Setting.STAFF_MODE_RESTORE, snapshot.encode());
        staffMode.put(uuid, snapshot);
        player.setAllowFlight(true);
        applyHidden(player);
        plugin.messages().send(player, "staffmode-on");
    }

    private void leaveStaffMode(Player player, Snapshot before) {
        staffMode.remove(player.getUniqueId());
        restoreFlight(player, before);
        plugin.settings().set(player, Setting.STAFF_MODE_RESTORE, "");
    }

    /** Creative and spectator own their flight, so only survival and adventure are put back. */
    private void restoreFlight(Player player, Snapshot before) {
        GameMode mode = player.getGameMode();
        if (mode != GameMode.SURVIVAL && mode != GameMode.ADVENTURE) {
            return;
        }
        if (before.allowFlight()) {
            player.setAllowFlight(true);
            return;
        }
        fallGrace.put(player.getUniqueId(), System.currentTimeMillis() + FALL_GRACE_MILLIS);
        player.setFlying(false);
        player.setAllowFlight(false);
    }

    /** Staff mode does not survive a relog; a snapshot still stored here means it never ended cleanly. */
    private void recover(Player player) {
        Snapshot left = Snapshot.decode(plugin.settings().get(player.getUniqueId(), Setting.STAFF_MODE_RESTORE));
        if (left == null) {
            return;
        }
        restoreFlight(player, left);
        plugin.settings().set(player, Setting.STAFF_MODE_RESTORE, "");
        plugin.getLogger().info("Restored " + player.getName() + "'s flight from a staff mode that did not end cleanly.");
    }

    /** A game mode switch resets flight, so staff mode puts it back once the switch has landed. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameMode(PlayerGameModeChangeEvent event) {
        Player player = event.getPlayer();
        if (!staffMode.containsKey(player.getUniqueId())) {
            return;
        }
        Schedulers.entity(plugin, player, () -> {
            if (staffMode.containsKey(player.getUniqueId())) {
                player.setAllowFlight(true);
            }
        }, () -> { });
    }

    /** Lowest, so the combat tag (ignoreCancelled) never sees a hit to or from a player in staff mode. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player victim) {
            UUID uuid = victim.getUniqueId();
            if (staffMode.containsKey(uuid)) {
                event.setCancelled(true);
                return;
            }
            if (event.getCause() == EntityDamageEvent.DamageCause.FALL) {
                Long until = fallGrace.remove(uuid);
                if (until != null && System.currentTimeMillis() < until) {
                    event.setCancelled(true);
                    return;
                }
            }
            if (event instanceof EntityDamageByEntityEvent byEntity) {
                Player attacker = attackerOf(byEntity);
                if (attacker != null && staffMode.containsKey(attacker.getUniqueId())) {
                    event.setCancelled(true);
                }
            }
        }
    }

    private Player attackerOf(EntityDamageByEntityEvent event) {
        if (event.getDamager() instanceof Player direct) {
            return direct;
        }
        if (event.getDamager() instanceof Projectile projectile && projectile.getShooter() instanceof Player shooter) {
            return shooter;
        }
        return null;
    }

    @EventHandler(ignoreCancelled = true)
    public void onHunger(FoodLevelChangeEvent event) {
        if (event.getEntity() instanceof Player player && staffMode.containsKey(player.getUniqueId())
                && event.getFoodLevel() < player.getFoodLevel()) {
            event.setCancelled(true);
        }
    }

    // --- what a vanished player must not do ---

    @EventHandler(ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player && isVanished(player.getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPickupArrow(PlayerPickupArrowEvent event) {
        if (isVanished(event.getPlayer().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onTarget(EntityTargetLivingEntityEvent event) {
        if (event.getTarget() instanceof Player player && isVanished(player.getUniqueId())) {
            event.setCancelled(true);
        }
    }

    /** Pressure plates, tripwire, turtle eggs, farmland, redstone ore and stepped-on shriekers all arrive as PHYSICAL. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onStep(PlayerInteractEvent event) {
        if (event.getAction() == Action.PHYSICAL && isVanished(event.getPlayer().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onVibration(BlockReceiveGameEvent event) {
        Entity source = event.getEntity();
        if (source instanceof Projectile projectile && projectile.getShooter() instanceof Entity shooter) {
            source = shooter;
        }
        if (source instanceof Player player && isVanished(player.getUniqueId())) {
            event.setCancelled(true);
        }
    }

    /** Vanilla broadcasts these to everyone, which would announce a vanished player as online. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onAdvancement(PlayerAdvancementDoneEvent event) {
        if (isVanished(event.getPlayer().getUniqueId()) && event.message() != null) {
            toStaff(event.message());
            event.message(null);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDeath(PlayerDeathEvent event) {
        if (isVanished(event.getPlayer().getUniqueId()) && event.deathMessage() != null) {
            toStaff(event.deathMessage());
            event.deathMessage(null);
        }
    }

    private void toStaff(Component line) {
        for (Player online : plugin.getServer().getOnlinePlayers()) {
            if (online.hasPermission(SEE)) {
                online.sendMessage(line);
            }
        }
        plugin.getServer().getConsoleSender().sendMessage(line);
    }

    /** The server list count and hover sample would otherwise still include vanished staff. */
    @EventHandler(ignoreCancelled = true)
    public void onPing(PaperServerListPingEvent event) {
        int hidden = 0;
        for (Player online : plugin.getServer().getOnlinePlayers()) {
            if (isVanished(online.getUniqueId())) {
                hidden++;
            }
        }
        if (hidden == 0) {
            return;
        }
        event.setNumPlayers(Math.max(0, event.getNumPlayers() - hidden));
        event.getListedPlayers().removeIf(info -> isVanished(info.id()));
    }

    /** Vanilla's whisper finds vanished players by name, so it runs as our /msg, which does not. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onVanillaWhisper(PlayerCommandPreprocessEvent event) {
        String message = event.getMessage();
        int space = message.indexOf(' ');
        String root = (space == -1 ? message.substring(1) : message.substring(1, space)).toLowerCase(Locale.ROOT);
        if (VANILLA_WHISPER.contains(root)) {
            event.setMessage("/msg" + (space == -1 ? "" : message.substring(space)));
        }
    }

    // --- join / quit ---

    /** Before the join completes, so the server never sends the vanished player to anyone who should not see them. */
    @EventHandler(priority = EventPriority.LOW)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        recover(player);
        loadVanish(player);
        applyViewer(player);
        if (isVanished(player.getUniqueId())) {
            applyHidden(player);
        }
        dropDemotedStaffChat(player);
        applyBridgeGuard(player);
    }

    /** After the welcome module has written the join line. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onJoinMessage(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (isVanished(player.getUniqueId())) {
            event.joinMessage(null);
            plugin.messages().send(player, "vanish-join");
        }
        if (player.hasPermission(SEE) && plugin.settings().enabled(player.getUniqueId(), Setting.STAFF_CHAT)) {
            plugin.messages().send(player, "staffchat-toggle-reminder");
        }
    }

    /** Before the settings cache drops the player, so the cleared snapshot is written. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        if (isVanished(uuid)) {
            quietQuit.add(uuid);
        }
        Snapshot before = staffMode.get(uuid);
        if (before != null) {
            leaveStaffMode(player, before);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onQuitMessage(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        if (quietQuit.remove(uuid)) {
            event.quitMessage(null);
        }
        vanished.remove(uuid);
        // Bukkit keeps player metadata by name across relogs, so it is dropped here and rebuilt on join.
        clearBridgeGuard(event.getPlayer());
    }

    private void tick() {
        long now = System.currentTimeMillis();
        fallGrace.values().removeIf(until -> until <= now);
        CombatModule combat = plugin.modules().get("combat") instanceof CombatModule module ? module : null;
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            UUID uuid = player.getUniqueId();
            if (!isVanished(uuid) || (combat != null && combat.isTagged(uuid))
                    || ScoreboardPosition.of(plugin.settings().get(uuid, Setting.SCOREBOARD)) == ScoreboardPosition.ACTIONBAR) {
                continue;
            }
            plugin.messages().actionBar(player, staffMode.containsKey(uuid) ? "staffmode-actionbar" : "vanish-actionbar");
        }
    }

    /** Flight as it was before staff mode, stored as {@code allowFlight,flying}. */
    record Snapshot(boolean allowFlight, boolean flying) {

        String encode() {
            return allowFlight + "," + flying;
        }

        static Snapshot decode(String stored) {
            if (stored == null || stored.isBlank()) {
                return null;
            }
            String[] parts = stored.split(",", -1);
            return new Snapshot(Boolean.parseBoolean(parts[0]), parts.length > 1 && Boolean.parseBoolean(parts[1]));
        }
    }
}
