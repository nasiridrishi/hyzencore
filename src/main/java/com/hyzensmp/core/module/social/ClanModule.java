package com.hyzensmp.core.module.social;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.module.chatfilter.ChatFilterModule;
import com.hyzensmp.core.module.economy.EconomyModule;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.util.Messages;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/** Clans ({@code G9}): an owner and members, a tag before the name in chat, clan chat. Kept in Postgres, mirrored in memory. */
public final class ClanModule implements Module, Listener {

    private final MiniMessage mini = MiniMessage.miniMessage();
    private final Map<Long, Clan> clans = new ConcurrentHashMap<>();
    private final Map<UUID, Long> memberOf = new ConcurrentHashMap<>();
    private final Map<UUID, Map<Long, Long>> invites = new HashMap<>();
    private final Set<UUID> chatToggled = ConcurrentHashMap.newKeySet();

    private HyzenCore plugin;
    private SerialWrites writes;
    private volatile boolean ready;

    @Override
    public String id() {
        return "clans";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        new ClanCommand(plugin, this).register("clan");
        if (plugin.database() == null) {
            plugin.getLogger().warning("Clans inactive: they need storage.type: postgres.");
            return;
        }
        this.writes = new SerialWrites(plugin.database());
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        resync().thenRun(() -> {
            ready = true;
            plugin.getLogger().info("Loaded " + clans.size() + " clan(s).");
        }).exceptionally(error -> {
            plugin.getLogger().severe("Could not load clans; /clan stays off until a restart: " + error.getMessage());
            return null;
        });
    }

    boolean ready() {
        return ready;
    }

    private CompletableFuture<Void> resync() {
        return writes.submit(ClanRepository::loadAll, loaded -> {
            clans.clear();
            memberOf.clear();
            clans.putAll(loaded);
            for (Clan clan : loaded.values()) {
                for (UUID member : clan.members().keySet()) {
                    memberOf.put(member, clan.id());
                }
            }
            return null;
        });
    }

    /** A failed write may still have committed, so memory is reloaded from the database. */
    <T> CompletableFuture<T> guarded(CompletableFuture<T> write) {
        return write.whenComplete((ignored, error) -> {
            if (error != null) {
                resync().exceptionally(again -> {
                    plugin.getLogger().severe("Could not reload clans after a failed change: " + again.getMessage());
                    return null;
                });
            }
        });
    }

    int maxMembers() {
        return Math.max(2, plugin.getConfig().getInt("modules.clans.max-members", 20));
    }

    BigDecimal cost() {
        return BigDecimal.valueOf(Math.max(0, plugin.getConfig().getDouble("modules.clans.creation-cost", 0)))
                .setScale(EconomyService.SCALE, RoundingMode.HALF_UP);
    }

    EconomyService economy() {
        return plugin.modules().get("economy") instanceof EconomyModule economy && economy.economy().transactional()
                ? economy.economy() : null;
    }

    boolean reserved(String word) {
        for (String blocked : plugin.getConfig().getStringList("modules.clans.reserved-names")) {
            if (blocked.equalsIgnoreCase(word)) {
                return true;
            }
        }
        return false;
    }

    Clan clanOf(UUID player) {
        Long id = memberOf.get(player);
        return id == null ? null : clans.get(id);
    }

    Clan byName(String name) {
        for (Clan clan : clans.values()) {
            if (clan.name().equalsIgnoreCase(name)) {
                return clan;
            }
        }
        return null;
    }

    /** The tag shown before a name in chat, or nothing. Safe from the async chat thread. */
    public Component chatTag(UUID player) {
        Clan clan = ready ? clanOf(player) : null;
        if (clan == null) {
            return Component.empty();
        }
        return mini.deserialize(plugin.getConfig().getString("modules.clans.chat-tag",
                "<dark_gray>[</dark_gray><aqua><tag></aqua><dark_gray>]</dark_gray> "), Messages.placeholder("tag", clan.tag()));
    }

    CompletableFuture<ClanRepository.Created> create(Player owner, String name, String tag) {
        UUID uuid = owner.getUniqueId();
        String ownerName = owner.getName();
        BigDecimal cost = cost();
        EconomyService economy = economy();
        return guarded(writes.submit(c -> ClanRepository.create(c, uuid, ownerName, name, tag, cost, economy), created -> {
            if (created.outcome() == ClanRepository.Outcome.OK) {
                clans.put(created.id(), new Clan(created.id(), name, tag, uuid, Map.of(uuid, ownerName)));
                memberOf.put(uuid, created.id());
                if (cost.signum() > 0 && economy != null) {
                    economy.refresh(uuid);
                }
            }
            return created;
        }));
    }

    /** False when this clan's invite to them is still standing, so a repeat does not reach their chat again. */
    synchronized boolean invite(Player owner, Clan clan, Player target) {
        Long pending = invites.getOrDefault(target.getUniqueId(), Map.of()).get(clan.id());
        if (pending != null && pending > System.currentTimeMillis()) {
            return false;
        }
        invites.computeIfAbsent(target.getUniqueId(), k -> new LinkedHashMap<>()).remove(clan.id());
        invites.get(target.getUniqueId()).put(clan.id(), System.currentTimeMillis() + inviteSeconds() * 1000L);
        return true;
    }

    int inviteSeconds() {
        return Math.max(10, plugin.getConfig().getInt("modules.clans.invite-seconds", 120));
    }

    /** With no name, the newest invite still standing. Takes the invite, so it is used at most once. */
    synchronized Clan takeInvite(UUID player, String clanName) {
        Map<Long, Long> mine = invites.get(player);
        if (mine == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        Clan found = null;
        for (Map.Entry<Long, Long> invite : mine.entrySet()) {
            Clan clan = clans.get(invite.getKey());
            if (invite.getValue() > now && clan != null && (clanName == null || clan.name().equalsIgnoreCase(clanName))) {
                found = clan;
            }
        }
        if (found != null) {
            mine.remove(found.id());
        }
        return found;
    }

    CompletableFuture<ClanRepository.Outcome> join(Player player, Clan clan) {
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        int max = maxMembers();
        return guarded(writes.submit(c -> ClanRepository.join(c, clan.id(), uuid, name, max), outcome -> {
            Clan current = clans.get(clan.id());
            if (outcome == ClanRepository.Outcome.OK && current != null) {
                Map<UUID, String> members = new HashMap<>(current.members());
                members.put(uuid, name);
                clans.put(clan.id(), new Clan(clan.id(), current.name(), current.tag(), current.owner(), members));
                memberOf.put(uuid, clan.id());
            }
            return outcome;
        }));
    }

    CompletableFuture<ClanRepository.Outcome> removeMember(Clan clan, UUID member) {
        return guarded(writes.submit(c -> ClanRepository.removeMember(c, clan.id(), member), outcome -> {
            Clan current = clans.get(clan.id());
            if (outcome == ClanRepository.Outcome.OK && current != null) {
                Map<UUID, String> members = new HashMap<>(current.members());
                members.remove(member);
                clans.put(clan.id(), new Clan(clan.id(), current.name(), current.tag(), current.owner(), members));
                memberOf.remove(member, clan.id());
                chatToggled.remove(member);
            }
            return outcome;
        }));
    }

    CompletableFuture<ClanRepository.Outcome> disband(Clan clan) {
        return guarded(writes.submit(c -> ClanRepository.disband(c, clan.id()), outcome -> {
            Clan gone = clans.remove(clan.id());
            if (gone != null) {
                for (UUID member : gone.members().keySet()) {
                    memberOf.remove(member, clan.id());
                    chatToggled.remove(member);
                }
            }
            return outcome;
        }));
    }

    void tellClan(Clan clan, String key, TagResolver... resolvers) {
        for (UUID member : clan.members().keySet()) {
            Player online = Bukkit.getPlayer(member);
            if (online != null) {
                plugin.messages().send(online, key, resolvers);
            }
        }
    }

    // --- clan chat ---

    void toggleChat(Player player) {
        if (clanOf(player.getUniqueId()) == null) {
            plugin.messages().send(player, "clan-none");
            return;
        }
        if (chatToggled.remove(player.getUniqueId())) {
            plugin.messages().send(player, "clan-chat-off");
            return;
        }
        chatToggled.add(player.getUniqueId());
        if (plugin.modules().get("party") instanceof PartyModule party) {
            party.clearChatToggle(player.getUniqueId());
        }
        plugin.messages().send(player, "clan-chat-on");
    }

    void clearChatToggle(UUID player) {
        chatToggled.remove(player);
    }

    void chat(Player from, String body) {
        Clan clan = clanOf(from.getUniqueId());
        if (clan == null) {
            plugin.messages().send(from, "clan-none");
            return;
        }
        if (!ChatFilterModule.allows(plugin, from, body, ChatFilterModule.Source.MSG)) {
            return;
        }
        Component line = mini.deserialize(plugin.getConfig().getString("modules.clans.chat-format",
                        "<aqua>[Clan]</aqua> <white><player></white> <dark_gray>»</dark_gray> <white><message></white>"),
                Messages.placeholder("player", from.getName()),
                Placeholder.component("message", Component.text(body)));
        for (UUID member : clan.members().keySet()) {
            Player online = Bukkit.getPlayer(member);
            if (online != null) {
                online.sendMessage(line);
            }
        }
        plugin.getLogger().info("[Clan " + clan.name() + "] " + from.getName() + ": " + body);
    }

    /** After staff chat, which registers first at the same priority and cancels its own lines. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        Player player = event.getPlayer();
        if (!chatToggled.contains(player.getUniqueId())) {
            return;
        }
        event.setCancelled(true);
        chat(player, PlainTextComponentSerializer.plainText().serialize(event.message()));
    }

    /** Keeps the name shown in /clan current after a rename. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        Clan clan = clanOf(uuid);
        if (clan == null || name.equals(clan.members().get(uuid))) {
            return;
        }
        writes.submit(c -> {
            FriendRepository.recordPlayer(c, uuid, name, false);
            return null;
        }, ignored -> {
            Clan current = clanOf(uuid);
            if (current != null) {
                Map<UUID, String> members = new HashMap<>(current.members());
                members.put(uuid, name);
                clans.put(current.id(), new Clan(current.id(), current.name(), current.tag(), current.owner(), members));
            }
            return null;
        }).exceptionally(error -> {
            plugin.getLogger().warning("Could not update " + name + "'s clan name: " + error.getMessage());
            return null;
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        chatToggled.remove(uuid);
        synchronized (this) {
            invites.remove(uuid);
        }
    }

    List<String> sortedMembers(Clan clan, Player viewer) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<UUID, String> member : clan.members().entrySet()) {
            Player online = Bukkit.getPlayer(member.getKey());
            boolean shown = online != null && viewer.canSee(online);
            out.add((member.getKey().equals(clan.owner()) ? "*" : "") + member.getValue() + (shown ? "" : " (offline)"));
        }
        out.sort(String.CASE_INSENSITIVE_ORDER);
        return out;
    }
}
