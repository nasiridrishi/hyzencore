package com.hyzensmp.core.module.social;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.module.staff.StaffModule;
import com.hyzensmp.core.settings.Setting;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/** Friends ({@code G9}): accepted both ways, kept in Postgres, with a join and leave notice and a menu. */
public final class FriendsModule implements Module, Listener {

    private static final long RENOTIFY_MILLIS = 5 * 60 * 1000L;

    private final Map<UUID, Map<UUID, String>> online = new ConcurrentHashMap<>();
    private final Map<String, Long> notified = new ConcurrentHashMap<>();

    private HyzenCore plugin;
    private SerialWrites writes;

    @Override
    public String id() {
        return "friends";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        new FriendCommand(plugin, this).register("friend");
        if (plugin.database() == null) {
            plugin.getLogger().warning("Friends inactive: they need storage.type: postgres.");
            return;
        }
        this.writes = new SerialWrites(plugin.database());
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        for (Player player : Bukkit.getOnlinePlayers()) {
            load(player, false);
        }
    }

    boolean available() {
        return writes != null;
    }

    int maxFriends() {
        return Math.max(1, plugin.getConfig().getInt("modules.friends.max-friends", 100));
    }

    int maxRequests() {
        return Math.max(1, plugin.getConfig().getInt("modules.friends.max-pending-requests", 20));
    }

    /** Online players only; false while their list is still loading. */
    public boolean areFriends(UUID a, UUID b) {
        Map<UUID, String> friends = online.get(a);
        return friends != null && friends.containsKey(b);
    }

    Map<UUID, String> cached(UUID player) {
        Map<UUID, String> friends = online.get(player);
        return friends == null ? Map.of() : Map.copyOf(friends);
    }

    CompletableFuture<FriendRepository.Result> request(Player sender, Player onlineTarget, String typedName) {
        UUID uuid = sender.getUniqueId();
        String name = sender.getName();
        UUID target = onlineTarget == null ? null : onlineTarget.getUniqueId();
        String targetName = onlineTarget == null ? typedName : onlineTarget.getName();
        return writes.submit(c -> FriendRepository.request(c, uuid, target, targetName, maxFriends(), maxRequests()),
                result -> befriended(uuid, name, result));
    }

    CompletableFuture<FriendRepository.Result> accept(Player player, String senderName) {
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        return writes.submit(c -> FriendRepository.accept(c, uuid, senderName, maxFriends()),
                result -> befriended(uuid, name, result));
    }

    CompletableFuture<FriendRepository.Result> deny(Player player, String senderName) {
        UUID uuid = player.getUniqueId();
        return writes.submit(c -> FriendRepository.deny(c, uuid, senderName));
    }

    CompletableFuture<FriendRepository.Result> remove(Player player, String otherName) {
        UUID uuid = player.getUniqueId();
        return writes.submit(c -> FriendRepository.remove(c, uuid, otherName), result -> {
            if (result.outcome() == FriendRepository.Outcome.REMOVED) {
                drop(uuid, result.other());
                drop(result.other(), uuid);
            }
            return result;
        });
    }

    CompletableFuture<FriendRepository.Overview> overview(UUID player) {
        return plugin.database().read(c -> FriendRepository.overview(c, player));
    }

    private FriendRepository.Result befriended(UUID player, String playerName, FriendRepository.Result result) {
        if (result.outcome() == FriendRepository.Outcome.ACCEPTED) {
            add(player, result.other(), result.name());
            add(result.other(), player, playerName);
        }
        return result;
    }

    private void add(UUID player, UUID friend, String name) {
        Map<UUID, String> friends = online.get(player);
        if (friends != null) {
            friends.put(friend, name);
        }
    }

    private void drop(UUID player, UUID friend) {
        Map<UUID, String> friends = online.get(player);
        if (friends != null) {
            friends.remove(friend);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        load(event.getPlayer(), true);
    }

    private void load(Player player, boolean announce) {
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        boolean seen = !hidden(player);
        writes.submit(c -> {
            FriendRepository.recordPlayer(c, uuid, name, seen);
            return FriendRepository.load(c, uuid);
        }, loaded -> {
            if (player.isOnline()) {
                online.put(uuid, new ConcurrentHashMap<>(loaded.friends()));
            }
            return loaded;
        }).thenAccept(loaded -> Schedulers.global(plugin, () -> {
            if (!player.isOnline()) {
                return;
            }
            if (announce) {
                notifyFriends(player, loaded.friends(), "friend-joined");
            }
            if (loaded.incoming() > 0) {
                plugin.messages().send(player, "friend-requests-waiting",
                        Messages.placeholder("count", String.valueOf(loaded.incoming())));
            }
        })).exceptionally(error -> {
            plugin.getLogger().warning("Could not load " + name + "'s friends: " + error.getMessage());
            return null;
        });
    }

    /** LOW: after staff marks a vanished quit (LOWEST), before the settings cache drops the player (NORMAL). */
    @EventHandler(priority = EventPriority.LOW)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        notifyFriends(player, cached(uuid), "friend-left");
        online.remove(uuid);
        boolean seen = !hidden(player);
        writes.submit(c -> {
            FriendRepository.recordPlayer(c, uuid, name, seen);
            return null;
        }).exceptionally(error -> {
            plugin.getLogger().warning("Could not record " + name + " leaving: " + error.getMessage());
            return null;
        });
    }

    private boolean hidden(Player player) {
        UUID uuid = player.getUniqueId();
        if (plugin.modules().get("staff") instanceof StaffModule staff && (staff.isVanished(uuid) || staff.quittingHidden(uuid))) {
            return true;
        }
        return player.hasPermission(StaffModule.VANISH) && plugin.settings().enabled(uuid, Setting.VANISH);
    }

    /** Vanished players stay hidden: only friends who can see them are told. */
    private void notifyFriends(Player subject, Map<UUID, String> friends, String key) {
        for (UUID friend : friends.keySet()) {
            Player other = Bukkit.getPlayer(friend);
            if (other != null && other.canSee(subject)) {
                plugin.messages().send(other, key, Messages.placeholder("player", subject.getName()));
            }
        }
    }

    void tell(UUID player, String key, TagResolver... resolvers) {
        Schedulers.global(plugin, () -> {
            Player target = Bukkit.getPlayer(player);
            if (target != null) {
                plugin.messages().send(target, key, resolvers);
            }
        });
    }

    /** Add, take back, add again: the request is stored each time, but the target hears of it once per window. */
    boolean firstNoticeIn(UUID sender, UUID target) {
        long now = System.currentTimeMillis();
        notified.values().removeIf(at -> now - at > RENOTIFY_MILLIS);
        return notified.putIfAbsent(sender + ">" + target, now) == null;
    }

    static TagResolver clickable(String tag, String command) {
        return TagResolver.resolver(tag, Tag.styling(ClickEvent.runCommand(command)));
    }
}
