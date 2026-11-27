package com.hyzensmp.core.module.social;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.module.chatfilter.ChatFilterModule;
import com.hyzensmp.core.util.Messages;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Tameable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.AreaEffectCloudApplyEvent;
import org.bukkit.event.entity.EntityCombustByEntityEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PotionSplashEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectTypeCategory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Parties ({@code G9}): memory only, gone once no member is online or one member is left. */
public final class PartyModule implements Module, Listener {

    private final MiniMessage mini = MiniMessage.miniMessage();
    private final Map<UUID, Party> partyOf = new HashMap<>();
    private final Map<UUID, Map<UUID, Long>> invites = new HashMap<>();
    private final Set<UUID> chatToggled = ConcurrentHashMap.newKeySet();

    private HyzenCore plugin;

    @Override
    public String id() {
        return "party";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        new PartyCommand(plugin, this).register("party");
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    @Override
    public void onDisable(HyzenCore plugin) {
        synchronized (this) {
            partyOf.clear();
            invites.clear();
        }
        chatToggled.clear();
    }

    private int maxSize() {
        return Math.max(2, plugin.getConfig().getInt("modules.party.max-size", 8));
    }

    private long inviteMillis() {
        return Math.max(10, plugin.getConfig().getInt("modules.party.invite-seconds", 60)) * 1000L;
    }

    public synchronized boolean sameParty(UUID a, UUID b) {
        Party party = partyOf.get(a);
        return party != null && party == partyOf.get(b);
    }

    synchronized void info(Player player) {
        Party party = partyOf.get(player.getUniqueId());
        if (party == null) {
            plugin.messages().send(player, "party-none");
            return;
        }
        List<String> names = new ArrayList<>();
        for (Map.Entry<UUID, String> member : party.members.entrySet()) {
            Player online = Bukkit.getPlayer(member.getKey());
            boolean shown = online != null && player.canSee(online);
            names.add((member.getKey().equals(party.leader) ? "*" : "") + member.getValue() + (shown ? "" : " (offline)"));
        }
        plugin.messages().send(player, "party-info",
                Messages.placeholder("leader", party.members.get(party.leader)),
                Messages.placeholder("count", String.valueOf(party.members.size())),
                Messages.placeholder("max", String.valueOf(maxSize())),
                Messages.placeholder("members", String.join(", ", names)));
    }

    synchronized void invite(Player leader, Player target) {
        UUID uuid = leader.getUniqueId();
        Party party = partyOf.get(uuid);
        if (party != null && !party.leader.equals(uuid)) {
            plugin.messages().send(leader, "party-not-leader");
            return;
        }
        if (partyOf.containsKey(target.getUniqueId())) {
            plugin.messages().send(leader, party != null && party == partyOf.get(target.getUniqueId())
                    ? "party-already-member" : "party-target-in-party", Messages.placeholder("player", target.getName()));
            return;
        }
        if (party != null && party.members.size() >= maxSize()) {
            plugin.messages().send(leader, "party-full", Messages.placeholder("max", String.valueOf(maxSize())));
            return;
        }
        Long pending = invites.getOrDefault(target.getUniqueId(), Map.of()).get(uuid);
        if (pending != null && pending > System.currentTimeMillis()) {
            plugin.messages().send(leader, "party-invite-pending", Messages.placeholder("player", target.getName()));
            return;
        }
        long seconds = inviteMillis() / 1000;
        invites.computeIfAbsent(target.getUniqueId(), k -> new LinkedHashMap<>()).remove(uuid);
        invites.get(target.getUniqueId()).put(uuid, System.currentTimeMillis() + inviteMillis());
        plugin.messages().send(leader, "party-invite-sent", Messages.placeholder("player", target.getName()),
                Messages.placeholder("seconds", String.valueOf(seconds)));
        plugin.messages().send(target, "party-invite-received", Messages.placeholder("player", leader.getName()),
                Messages.placeholder("seconds", String.valueOf(seconds)),
                FriendsModule.clickable("accept", "/party accept " + leader.getName()));
    }

    /** With no name, the newest invite still standing. */
    synchronized void accept(Player player, String fromName) {
        UUID uuid = player.getUniqueId();
        if (partyOf.containsKey(uuid)) {
            plugin.messages().send(player, "party-already-in");
            return;
        }
        Map<UUID, Long> mine = invites.getOrDefault(uuid, Map.of());
        long now = System.currentTimeMillis();
        UUID inviter = null;
        for (Map.Entry<UUID, Long> invite : mine.entrySet()) {
            Player from = Bukkit.getPlayer(invite.getKey());
            if (invite.getValue() > now && from != null && (fromName == null || from.getName().equalsIgnoreCase(fromName))) {
                inviter = invite.getKey();
            }
        }
        if (inviter == null) {
            plugin.messages().send(player, "party-no-invite");
            return;
        }
        mine.remove(inviter);
        Player leader = Bukkit.getPlayer(inviter);
        Party party = partyOf.get(inviter);
        if (party != null && !party.leader.equals(inviter)) {
            plugin.messages().send(player, "party-no-invite");
            return;
        }
        if (party != null && party.members.size() >= maxSize()) {
            plugin.messages().send(player, "party-full", Messages.placeholder("max", String.valueOf(maxSize())));
            return;
        }
        if (party == null) {
            party = new Party(inviter, leader.getName());
            partyOf.put(inviter, party);
        }
        party.members.put(uuid, player.getName());
        partyOf.put(uuid, party);
        invites.remove(uuid);
        tellParty(party, "party-joined", Messages.placeholder("player", player.getName()));
    }

    synchronized void leave(Player player) {
        Party party = partyOf.get(player.getUniqueId());
        if (party == null) {
            plugin.messages().send(player, "party-none");
            return;
        }
        plugin.messages().send(player, "party-left");
        removeMember(party, player.getUniqueId(), "party-member-left");
    }

    synchronized void kick(Player leader, String name) {
        Party party = partyOf.get(leader.getUniqueId());
        if (party == null) {
            plugin.messages().send(leader, "party-none");
            return;
        }
        if (!party.leader.equals(leader.getUniqueId())) {
            plugin.messages().send(leader, "party-not-leader");
            return;
        }
        UUID target = null;
        for (Map.Entry<UUID, String> member : party.members.entrySet()) {
            if (member.getValue().equalsIgnoreCase(name) && !member.getKey().equals(leader.getUniqueId())) {
                target = member.getKey();
            }
        }
        if (target == null) {
            plugin.messages().send(leader, "party-not-member", Messages.placeholder("player", name));
            return;
        }
        String kicked = party.members.get(target);
        Player online = Bukkit.getPlayer(target);
        if (online != null) {
            plugin.messages().send(online, "party-kicked");
        }
        removeMember(party, target, "party-member-kicked");
        plugin.messages().send(leader, "party-kick-done", Messages.placeholder("player", kicked));
    }

    private void removeMember(Party party, UUID uuid, String notice) {
        String name = party.members.remove(uuid);
        partyOf.remove(uuid);
        chatToggled.remove(uuid);
        if (party.members.size() < 2 || online(party).isEmpty()) {
            disband(party);
            return;
        }
        tellParty(party, notice, Messages.placeholder("player", name));
        if (uuid.equals(party.leader)) {
            promote(party);
        }
    }

    private void promote(Party party) {
        List<Player> online = online(party);
        party.leader = online.isEmpty() ? party.members.keySet().iterator().next() : online.getFirst().getUniqueId();
        tellParty(party, "party-new-leader", Messages.placeholder("player", party.members.get(party.leader)));
    }

    private void disband(Party party) {
        for (UUID member : party.members.keySet()) {
            partyOf.remove(member);
            chatToggled.remove(member);
            Player online = Bukkit.getPlayer(member);
            if (online != null) {
                plugin.messages().send(online, "party-disbanded");
            }
        }
        party.members.clear();
    }

    private List<Player> online(Party party) {
        List<Player> out = new ArrayList<>();
        for (UUID member : party.members.keySet()) {
            Player online = Bukkit.getPlayer(member);
            if (online != null) {
                out.add(online);
            }
        }
        return out;
    }

    private void tellParty(Party party, String key, TagResolver... resolvers) {
        for (Player member : online(party)) {
            plugin.messages().send(member, key, resolvers);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public synchronized void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        chatToggled.remove(uuid);
        invites.remove(uuid);
        for (Iterator<Map<UUID, Long>> it = invites.values().iterator(); it.hasNext(); ) {
            Map<UUID, Long> pending = it.next();
            pending.remove(uuid);
            if (pending.isEmpty()) {
                it.remove();
            }
        }
        Party party = partyOf.get(uuid);
        if (party == null) {
            return;
        }
        List<Player> stillOnline = new ArrayList<>(online(party));
        stillOnline.removeIf(p -> p.getUniqueId().equals(uuid));
        if (stillOnline.isEmpty()) {
            disband(party);
            return;
        }
        if (party.leader.equals(uuid)) {
            party.leader = stillOnline.getFirst().getUniqueId();
            for (Player member : stillOnline) {
                plugin.messages().send(member, "party-new-leader", Messages.placeholder("player", party.members.get(party.leader)));
            }
        }
    }

    /** No hit between party members, before the combat tag (NORMAL) so no one is tagged by it either. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent event) {
        if (shielded(event.getEntity(), event.getDamager())
                || shielded(event.getEntity(), event.getDamageSource().getCausingEntity())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onCombust(EntityCombustByEntityEvent event) {
        if (shielded(event.getEntity(), event.getCombuster())) {
            event.setCancelled(true);
        }
    }

    /** Only harmful potions are held back, so a healing splash still reaches the party. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onSplash(PotionSplashEvent event) {
        if (!harmful(event.getPotion().getEffects())) {
            return;
        }
        for (LivingEntity hit : event.getAffectedEntities()) {
            if (shielded(hit, event.getPotion())) {
                event.setIntensity(hit, 0);
            }
        }
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onCloud(AreaEffectCloudApplyEvent event) {
        AreaEffectCloud cloud = event.getEntity();
        List<PotionEffect> effects = new ArrayList<>(cloud.getCustomEffects());
        if (cloud.getBasePotionType() != null) {
            effects.addAll(cloud.getBasePotionType().getPotionEffects());
        }
        if (harmful(effects)) {
            event.getAffectedEntities().removeIf(hit -> shielded(hit, cloud));
        }
    }

    private boolean shielded(Entity victim, Entity damager) {
        if (!(victim instanceof Player target) || plugin.getConfig().getBoolean("modules.party.friendly-fire", false)) {
            return false;
        }
        Player attacker = attacker(damager);
        return attacker != null && !attacker.equals(target) && sameParty(attacker.getUniqueId(), target.getUniqueId());
    }

    private static Player attacker(Entity damager) {
        if (damager instanceof Player direct) {
            return direct;
        }
        if (damager instanceof Projectile projectile && projectile.getShooter() instanceof Player shooter) {
            return shooter;
        }
        if (damager instanceof AreaEffectCloud cloud && cloud.getSource() instanceof Player thrower) {
            return thrower;
        }
        if (damager instanceof Tameable pet && pet.getOwner() instanceof Player owner) {
            return owner;
        }
        return null;
    }

    private static boolean harmful(Collection<PotionEffect> effects) {
        for (PotionEffect effect : effects) {
            if (effect.getType().getCategory() == PotionEffectTypeCategory.HARMFUL) {
                return true;
            }
        }
        return false;
    }

    // --- party chat ---

    void toggleChat(Player player) {
        synchronized (this) {
            if (!partyOf.containsKey(player.getUniqueId())) {
                plugin.messages().send(player, "party-none");
                return;
            }
        }
        if (chatToggled.remove(player.getUniqueId())) {
            plugin.messages().send(player, "party-chat-off");
            return;
        }
        chatToggled.add(player.getUniqueId());
        if (plugin.modules().get("clans") instanceof ClanModule clans) {
            clans.clearChatToggle(player.getUniqueId());
        }
        plugin.messages().send(player, "party-chat-on");
    }

    void clearChatToggle(UUID player) {
        chatToggled.remove(player);
    }

    void chat(Player from, String body) {
        List<Player> recipients;
        synchronized (this) {
            Party party = partyOf.get(from.getUniqueId());
            if (party == null) {
                plugin.messages().send(from, "party-none");
                return;
            }
            recipients = online(party);
        }
        if (!ChatFilterModule.allows(plugin, from, body, ChatFilterModule.Source.MSG)) {
            return;
        }
        Component line = mini.deserialize(plugin.getConfig().getString("modules.party.chat-format",
                        "<light_purple>[Party]</light_purple> <white><player></white> <dark_gray>»</dark_gray> <white><message></white>"),
                Messages.placeholder("player", from.getName()),
                Placeholder.component("message", Component.text(body)));
        for (Player member : recipients) {
            member.sendMessage(line);
        }
        plugin.getLogger().info("[Party] " + from.getName() + ": " + body);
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
}
