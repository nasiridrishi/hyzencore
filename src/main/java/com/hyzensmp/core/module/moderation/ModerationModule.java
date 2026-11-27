package com.hyzensmp.core.module.moderation;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.module.combat.CombatModule;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerKickEvent;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/** Bans ({@code S6}, #69) and per-staff rollback ({@code S7}, #59), stored in {@code hyzen_bans}. */
public final class ModerationModule implements Module, Listener {

    static final String BAN = "hyzen.staff.ban";
    static final String PERMANENT = "hyzen.staff.ban.permanent";
    static final String ROLLBACK = "hyzen.staff.ban.rollback";
    static final String STAFF_CHAT = "hyzen.staff.chat";
    static final String CONSOLE = "Console";
    static final int MAX_REASON = 256;
    private static final int HISTORY_LIMIT = 50;
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT).withZone(ZoneOffset.UTC);

    record Target(UUID uuid, String name) {
    }

    private final Set<String> bannedNames = ConcurrentHashMap.newKeySet();
    private final Set<String> staffNames = ConcurrentHashMap.newKeySet();

    private HyzenCore plugin;
    private BanRepository repository;
    private CombatModule combat;
    private String appeal;
    private Duration maxLength;

    @Override
    public String id() {
        return "moderation";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        this.appeal = plugin.getConfig().getString("modules.moderation.appeal", "");
        this.maxLength = Duration.ofDays(Math.max(1, plugin.getConfig().getInt("modules.moderation.max-days", 3650)));

        new BanCommand(plugin, this).register("ban");
        new UnbanCommand(plugin, this).register("unban");
        new BanHistoryCommand(plugin, this).register("banhistory");
        new BanRollbackCommand(plugin, this).register("banrollback");

        if (plugin.database() == null) {
            plugin.getLogger().warning("Bans inactive: they need storage.type: postgres. Nobody is kept out.");
            return;
        }
        this.repository = new BanRepository(plugin.database());
        this.combat = plugin.modules().get("combat") instanceof CombatModule module ? module : null;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        repository.openNames().thenAccept(names -> {
            bannedNames.addAll(names.banned());
            staffNames.addAll(names.staff());
        }).exceptionally(error -> {
            plugin.getLogger().warning("Could not load ban names for tab completion: " + error.getMessage());
            return null;
        });
        // Runs once the server ticks, after vanilla commands are registered.
        Schedulers.globalLater(plugin, this::checkCommandOwnership, 1L);
    }

    boolean available() {
        return repository != null;
    }

    Duration maxLength() {
        return maxLength;
    }

    Set<String> bannedNames() {
        return bannedNames;
    }

    Set<String> staffNames() {
        return staffNames;
    }

    // --- login ---

    @EventHandler(priority = EventPriority.LOW)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            return;
        }
        Ban ban;
        try {
            ban = repository.activeBlocking(event.getUniqueId());
        } catch (SQLException failed) {
            plugin.getLogger().severe("Could not check bans for " + event.getName() + ", letting them in: "
                    + failed.getMessage());
            return;
        }
        if (ban != null) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_BANNED, screen(ban));
        }
    }

    // --- actions ---

    CompletableFuture<Target> resolve(String name, boolean asStaff) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) {
            return CompletableFuture.completedFuture(new Target(online.getUniqueId(), online.getName()));
        }
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
        if (cached != null && cached.hasPlayedBefore()) {
            return CompletableFuture.completedFuture(
                    new Target(cached.getUniqueId(), cached.getName() == null ? name : cached.getName()));
        }
        return repository.nameLookup(name, asStaff);
    }

    void ban(CommandSender sender, Target target, String reason, Duration length) {
        repository.ban(target.uuid(), target.name(), reason, uuidOf(sender), nameOf(sender), length,
                        sender.hasPermission(PERMANENT))
                .thenAccept(issued -> Schedulers.global(plugin, () -> {
                    Ban ban = issued.ban();
                    if (ban == null) {
                        plugin.messages().send(sender, "ban-blacklisted", Messages.placeholder("player", target.name()));
                        return;
                    }
                    bannedNames.add(ban.bannedName());
                    if (ban.staff() != null) {
                        staffNames.add(ban.staffName());
                    }
                    TagResolver player = Messages.placeholder("player", ban.bannedName());
                    TagResolver time = length(ban);
                    plugin.messages().send(sender, "ban-done", player, time);
                    if (issued.replaced()) {
                        plugin.messages().send(sender, "ban-replaced", player);
                    }
                    announce(sender, "ban-staff-broadcast", Messages.placeholder("staff", ban.staffName()), player,
                            time, Messages.placeholder("reason", ban.reason()));
                    plugin.getLogger().info("Ban #" + ban.id() + ": " + ban.staffName() + " banned " + ban.bannedName()
                            + " (" + ban.banned() + ") " + (ban.permanent() ? "permanently" : "for " + lengthText(ban))
                            + ": " + ban.reason() + (issued.replaced() ? " (replaces their earlier ban)" : ""));
                    kick(ban);
                }))
                .exceptionally(error -> fail(sender, "ban", error));
    }

    void unban(CommandSender sender, Target target, String reason) {
        repository.unban(target.uuid(), uuidOf(sender), nameOf(sender), reason, sender.hasPermission(PERMANENT))
                .thenAccept(result -> Schedulers.global(plugin, () -> {
                    TagResolver player = Messages.placeholder("player", target.name());
                    if (result.ban() == null) {
                        plugin.messages().send(sender, "unban-not-banned", player);
                        return;
                    }
                    if (!result.lifted()) {
                        plugin.messages().send(sender, "unban-needs-permanent", player);
                        return;
                    }
                    bannedNames.remove(result.ban().bannedName());
                    plugin.messages().send(sender, "unban-done", player);
                    announce(sender, "unban-staff-broadcast", Messages.placeholder("staff", nameOf(sender)), player);
                    plugin.getLogger().info("Ban #" + result.ban().id() + " lifted by " + nameOf(sender) + " ("
                            + target.name() + ")" + (reason == null ? "" : ": " + reason));
                }))
                .exceptionally(error -> fail(sender, "unban", error));
    }

    void previewRollback(CommandSender sender, Target staff) {
        repository.countActiveBy(staff.uuid()).thenAccept(count -> {
            TagResolver name = Messages.placeholder("staff", staff.name());
            if (count == 0) {
                plugin.messages().send(sender, "rollback-none", name);
            } else {
                plugin.messages().send(sender, "rollback-confirm", name, Messages.placeholder("count", String.valueOf(count)));
            }
        }).exceptionally(error -> fail(sender, "rollback preview", error));
    }

    void rollback(CommandSender sender, Target staff) {
        repository.rollback(staff.uuid(), staff.name(), uuidOf(sender), nameOf(sender))
                .thenAccept(freed -> Schedulers.global(plugin, () -> {
                    TagResolver name = Messages.placeholder("staff", staff.name());
                    if (freed.isEmpty()) {
                        plugin.messages().send(sender, "rollback-none", name);
                        return;
                    }
                    freed.forEach(bannedNames::remove);
                    TagResolver count = Messages.placeholder("count", String.valueOf(freed.size()));
                    TagResolver players = Messages.placeholder("players", String.join(", ", freed));
                    plugin.messages().send(sender, "rollback-done", name, count, players);
                    announce(sender, "rollback-staff-broadcast", Messages.placeholder("by", nameOf(sender)), name, count);
                    plugin.getLogger().info(nameOf(sender) + " rolled back " + freed.size() + " ban(s) by "
                            + staff.name() + ": " + String.join(", ", freed));
                }))
                .exceptionally(error -> fail(sender, "rollback", error));
    }

    void history(CommandSender sender, Target target) {
        repository.history(target.uuid(), HISTORY_LIMIT).thenAccept(history -> {
            TagResolver player = Messages.placeholder("player", target.name());
            if (history.bans().isEmpty()) {
                plugin.messages().send(sender, "banhistory-empty", player);
                return;
            }
            plugin.messages().send(sender, "banhistory-header", player,
                    Messages.placeholder("count", String.valueOf(history.total())));
            Instant now = Instant.now();
            for (Ban ban : history.bans()) {
                sender.sendMessage(plugin.messages().render("banhistory-line",
                        Messages.placeholder("id", String.valueOf(ban.id())),
                        Messages.placeholder("date", DATE.format(ban.issuedAt())),
                        length(ban),
                        Messages.placeholder("staff", ban.staffName()),
                        Messages.placeholder("reason", ban.reason()),
                        Placeholder.component("status", status(ban, now))));
            }
            if (history.total() > history.bans().size()) {
                plugin.messages().send(sender, "banhistory-more",
                        Messages.placeholder("count", String.valueOf(history.total() - history.bans().size())));
            }
        }).exceptionally(error -> fail(sender, "history", error));
    }

    // --- rendering ---

    private Component screen(Ban ban) {
        Component time = ban.permanent()
                ? plugin.messages().render("ban-permanent")
                : Component.text(Durations.format(Duration.between(Instant.now(), ban.expiresAt())));
        return plugin.messages().render("ban-screen",
                Messages.placeholder("reason", ban.reason()),
                Placeholder.component("time", time),
                Placeholder.parsed("appeal", appeal));
    }

    private TagResolver length(Ban ban) {
        return Placeholder.component("time", ban.permanent()
                ? plugin.messages().render("ban-permanent") : Component.text(lengthText(ban)));
    }

    private static String lengthText(Ban ban) {
        return ban.permanent() ? "permanent" : Durations.format(Duration.between(ban.issuedAt(), ban.expiresAt()));
    }

    private Component status(Ban ban, Instant now) {
        if (ban.active(now)) {
            return ban.permanent() ? plugin.messages().render("banhistory-active-permanent")
                    : plugin.messages().render("banhistory-active", Messages.placeholder("time",
                    Durations.format(Duration.between(now, ban.expiresAt()))));
        }
        if (ban.liftKind() == null) {
            return plugin.messages().render("banhistory-expired");
        }
        TagResolver by = Messages.placeholder("by", ban.liftedByName());
        return switch (ban.liftKind()) {
            case "MANUAL" -> plugin.messages().render("banhistory-unbanned", by);
            case "ROLLBACK" -> plugin.messages().render("banhistory-rolledback", by);
            case "REPLACED" -> plugin.messages().render("banhistory-replaced");
            default -> plugin.messages().render("banhistory-expired");
        };
    }

    // --- side effects ---

    private void kick(Ban ban) {
        Player online = plugin.getServer().getPlayer(ban.banned());
        if (online == null) {
            return;
        }
        Schedulers.entity(plugin, online, () -> {
            if (combat != null) {
                combat.forgive(online.getUniqueId());
            }
            online.kick(screen(ban), PlayerKickEvent.Cause.BANNED);
        }, () -> { });
    }

    private void announce(CommandSender issuer, String key, TagResolver... resolvers) {
        for (Player staff : plugin.getServer().getOnlinePlayers()) {
            if (staff != issuer && staff.hasPermission(STAFF_CHAT)) {
                plugin.messages().send(staff, key, resolvers);
            }
        }
    }

    private void checkCommandOwnership() {
        for (String name : List.of("ban", "unban", "pardon", "banhistory", "banrollback")) {
            Command command = plugin.getServer().getCommandMap().getCommand(name);
            if (!(command instanceof PluginCommand owned) || owned.getPlugin() != plugin) {
                plugin.getLogger().warning("/" + name + " is not HyzenCore's (it resolves to "
                        + (command == null ? "nothing" : command.getClass().getSimpleName()) + ").");
            }
        }
    }

    private Void fail(CommandSender sender, String what, Throwable error) {
        plugin.messages().send(sender, "ban-failed");
        plugin.getLogger().warning("Ban " + what + " failed: " + error.getMessage());
        return null;
    }

    private static UUID uuidOf(CommandSender sender) {
        return sender instanceof Player player ? player.getUniqueId() : null;
    }

    private static String nameOf(CommandSender sender) {
        return sender instanceof Player player ? player.getName() : CONSOLE;
    }
}
