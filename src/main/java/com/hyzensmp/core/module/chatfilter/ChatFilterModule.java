package com.hyzensmp.core.module.chatfilter;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.module.moderation.Durations;
import com.hyzensmp.core.util.Messages;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.inventory.ItemStack;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/** The swear filter ({@code S44}, #160), its warnings and automatic mutes, and staff mutes ({@code S45}, #161). */
public final class ChatFilterModule implements Module, Listener {

    static final String MUTE = "hyzen.staff.mute";
    static final String WARNINGS = "hyzen.staff.warnings";
    static final String BYPASS = "hyzen.chatfilter.bypass";
    static final String STAFF_CHAT = "hyzen.staff.chat";
    static final String CONSOLE = "Console";
    static final String FILTER = "Chat filter";
    static final int MAX_REASON = 256;
    private static final int MAX_CONTENT = 256;
    private static final int WARNING_LINES = 10;
    private static final int MUTE_LINES = 5;
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    /** Where filtered text came from; stored with each warning. Signs stay writable while muted. */
    public enum Source { CHAT, MSG, COMMAND, AUCTION, SIGN }

    record Target(UUID uuid, String name) {
    }

    /** Active mutes of anyone who joined, loaded at pre-login so a restart keeps them. */
    private final Map<UUID, Mute> mutes = new ConcurrentHashMap<>();

    private HyzenCore plugin;
    private MuteRepository repository;
    private WordFilter filter;
    private int threshold;
    private Duration decay;
    private Duration autoLength;
    private Duration maxLength;
    private boolean signs;
    private boolean anvils;
    private Set<String> commands;

    @Override
    public String id() {
        return "chatfilter";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        ConfigurationSection config = plugin.getConfig().getConfigurationSection("modules.chatfilter");
        if (config == null) {
            config = plugin.getConfig().createSection("modules.chatfilter");
        }
        this.filter = WordFilter.of(config.getStringList("words"), config.getStringList("allow"), plugin.getLogger()::warning);
        this.threshold = Math.max(1, config.getInt("warnings-to-mute", 3));
        this.decay = Duration.ofDays(Math.max(1, config.getInt("warning-decay-days", 7)));
        this.autoLength = duration(config.getString("auto-mute", "24h"), Duration.ofHours(24));
        this.maxLength = Duration.ofDays(Math.max(1, config.getInt("max-mute-days", 365)));
        this.signs = config.getBoolean("signs", true);
        this.anvils = config.getBoolean("anvils", true);
        Set<String> labels = new HashSet<>();
        for (String label : config.getStringList("commands")) {
            labels.add(label.toLowerCase(Locale.ROOT).replaceFirst("^/", ""));
        }
        this.commands = Set.copyOf(labels);

        new MuteCommand(plugin, this).register("mute");
        new UnmuteCommand(plugin, this).register("unmute");
        new WarningsCommand(plugin, this).register("warnings");
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.getLogger().info("Chat filter on with " + filter.size() + " word(s).");

        if (plugin.database() == null) {
            plugin.getLogger().warning("Chat warnings and mutes inactive: they need storage.type: postgres. "
                    + "The filter still blocks.");
            return;
        }
        this.repository = new MuteRepository(plugin.database());
        for (Player online : plugin.getServer().getOnlinePlayers()) {
            repository.activeFor(online.getUniqueId()).thenAccept(mute -> remember(online.getUniqueId(), mute))
                    .exceptionally(error -> {
                        plugin.getLogger().warning("Could not load " + online.getName() + "'s mute: " + error.getMessage());
                        return null;
                    });
        }
    }

    private Duration duration(String raw, Duration fallback) {
        Duration parsed = raw == null ? null : Durations.parse(raw.trim());
        if (parsed == null) {
            plugin.getLogger().warning("modules.chatfilter.auto-mute: '" + raw + "' is not a duration; using "
                    + Durations.format(fallback) + ".");
            return fallback;
        }
        return parsed;
    }

    boolean available() {
        return repository != null;
    }

    Duration maxLength() {
        return maxLength;
    }

    Set<String> mutedNames() {
        Instant now = Instant.now();
        Set<String> names = new HashSet<>();
        for (Mute mute : mutes.values()) {
            if (mute.active(now)) {
                names.add(mute.mutedName());
            }
        }
        return names;
    }

    // --- the check other modules call ---

    /** True when the module is off or the text may go out; otherwise the player was told why. */
    public static boolean allows(HyzenCore plugin, Player player, String text, Source source) {
        return !(plugin.modules().get("chatfilter") instanceof ChatFilterModule module) || module.allow(player, text, source);
    }

    /** Unnamed items are not speech, so only a custom name is checked, and a mute only stops named listings. */
    public static boolean allowsItemName(HyzenCore plugin, Player player, ItemStack item) {
        if (item == null || !item.hasItemMeta() || !item.getItemMeta().hasDisplayName()) {
            return true;
        }
        return allows(plugin, player, PLAIN.serialize(item.getItemMeta().displayName()), Source.AUCTION);
    }

    /** Safe from any thread: the mute map is concurrent and the warning is written async. */
    boolean allow(Player player, String text, Source source) {
        if (source != Source.SIGN) {
            Mute mute = activeMute(player.getUniqueId());
            if (mute != null) {
                plugin.messages().send(player, source == Source.AUCTION ? "muted-listing" : "muted",
                        Messages.placeholder("time", timeLeft(mute)), Messages.placeholder("reason", mute.reason()));
                return false;
            }
        }
        if (player.hasPermission(BYPASS)) {
            return true;
        }
        String word = filter.check(text);
        if (word == null) {
            return true;
        }
        plugin.messages().send(player, switch (source) {
            case AUCTION -> "filter-blocked-listing";
            case SIGN -> "filter-blocked-sign";
            default -> "filter-blocked";
        });
        plugin.getLogger().info("Chat filter blocked " + player.getName() + " (" + source.name().toLowerCase(Locale.ROOT)
                + ", '" + word + "'): " + text);
        warn(player, source, word, text);
        return false;
    }

    private Mute activeMute(UUID uuid) {
        Mute mute = mutes.get(uuid);
        if (mute == null) {
            return null;
        }
        if (!mute.active(Instant.now())) {
            mutes.remove(uuid, mute);
            return null;
        }
        return mute;
    }

    private void remember(UUID uuid, Mute mute) {
        if (mute == null || !mute.active(Instant.now())) {
            mutes.remove(uuid);
        } else {
            mutes.put(uuid, mute);
        }
    }

    private void warn(Player player, Source source, String word, String text) {
        if (repository == null) {
            return;
        }
        String content = text.length() > MAX_CONTENT ? text.substring(0, MAX_CONTENT) : text;
        String reason = "Chat filter: " + threshold + " warning(s) in " + decay.toDays() + "d";
        repository.warn(player.getUniqueId(), player.getName(), source.name(), word, content, threshold, decay,
                        autoLength, reason, FILTER)
                .thenAccept(warned -> {
                    TagResolver count = Messages.placeholder("count", String.valueOf(warned.live()));
                    TagResolver max = Messages.placeholder("max", String.valueOf(threshold));
                    if (warned.mute() == null) {
                        plugin.messages().send(player, "filter-warning", count, max,
                                Messages.placeholder("time", Durations.format(autoLength)));
                        return;
                    }
                    remember(player.getUniqueId(), warned.mute());
                    if (!warned.fresh()) {
                        return;
                    }
                    Mute mute = warned.mute();
                    TagResolver time = Messages.placeholder("time", lengthText(mute));
                    plugin.messages().send(player, "filter-auto-muted", count, max, time);
                    announce(null, "mute-auto-staff-broadcast", Messages.placeholder("player", mute.mutedName()), time, count,
                            Messages.placeholder("word", word));
                    plugin.getLogger().info("Mute #" + mute.id() + ": " + mute.mutedName() + " (" + mute.muted()
                            + ") muted automatically for " + lengthText(mute) + " after " + warned.live() + " warning(s).");
                })
                .exceptionally(error -> {
                    plugin.getLogger().warning("Could not record a chat warning for " + player.getName() + ": "
                            + error.getMessage());
                    return null;
                });
    }

    // --- listeners ---

    /** After staff chat (LOWEST, cancels its own lines), before ranks and the settings filter. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        if (!allow(event.getPlayer(), PLAIN.serialize(event.message()), Source.CHAT)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        String line = event.getMessage();
        int space = line.indexOf(' ');
        String label = (space < 0 ? line.substring(1) : line.substring(1, space)).toLowerCase(Locale.ROOT);
        if (!commands.contains(label)) {
            return;
        }
        if (!allow(event.getPlayer(), space < 0 ? "" : line.substring(space + 1), Source.COMMAND)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSign(SignChangeEvent event) {
        if (!signs) {
            return;
        }
        StringBuilder text = new StringBuilder();
        for (Component line : event.lines()) {
            text.append(line == null ? "" : PLAIN.serialize(line)).append(' ');
        }
        if (!text.toString().isBlank() && !allow(event.getPlayer(), text.toString().trim(), Source.SIGN)) {
            event.setCancelled(true);
        }
    }

    /** Fires per keystroke, so no warning: the result just stays empty. Menus built on anvils have no location. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onAnvil(PrepareAnvilEvent event) {
        String rename = event.getView().getRenameText();
        if (!anvils || rename == null || rename.isBlank() || event.getInventory().getLocation() == null
                || event.getView().getPlayer().hasPermission(BYPASS)) {
            return;
        }
        if (filter.check(rename) != null) {
            event.setResult(null);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (repository == null || event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            return;
        }
        try {
            remember(event.getUniqueId(), repository.activeBlocking(event.getUniqueId()));
        } catch (SQLException failed) {
            plugin.getLogger().severe("Could not load the mute of " + event.getName() + ", they can talk: "
                    + failed.getMessage());
        }
    }

    // --- staff actions ---

    CompletableFuture<Target> resolve(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) {
            return CompletableFuture.completedFuture(new Target(online.getUniqueId(), online.getName()));
        }
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
        if (cached != null && cached.hasPlayedBefore()) {
            return CompletableFuture.completedFuture(
                    new Target(cached.getUniqueId(), cached.getName() == null ? name : cached.getName()));
        }
        return repository.nameLookup(name);
    }

    void mute(CommandSender sender, Target target, String reason, Duration length) {
        repository.mute(target.uuid(), target.name(), reason, uuidOf(sender), nameOf(sender), length)
                .thenAccept(issued -> {
                    Mute mute = issued.mute();
                    remember(mute.muted(), mute);
                    TagResolver player = Messages.placeholder("player", mute.mutedName());
                    TagResolver time = Messages.placeholder("time", lengthText(mute));
                    TagResolver why = Messages.placeholder("reason", mute.reason());
                    plugin.messages().send(sender, "mute-done", player, time);
                    if (issued.replaced()) {
                        plugin.messages().send(sender, "mute-replaced", player);
                    }
                    announce(sender, "mute-staff-broadcast", Messages.placeholder("staff", mute.staffName()), player, time, why);
                    Player online = plugin.getServer().getPlayer(mute.muted());
                    if (online != null && online != sender) {
                        plugin.messages().send(online, "mute-notify", time, why);
                    }
                    plugin.getLogger().info("Mute #" + mute.id() + ": " + mute.staffName() + " muted " + mute.mutedName()
                            + " (" + mute.muted() + ") for " + lengthText(mute) + ": " + mute.reason()
                            + (issued.replaced() ? " (replaces their earlier mute)" : ""));
                })
                .exceptionally(error -> fail(sender, "mute", error));
    }

    void unmute(CommandSender sender, Target target, String reason) {
        repository.unmute(target.uuid(), uuidOf(sender), nameOf(sender), reason)
                .thenAccept(mute -> {
                    TagResolver player = Messages.placeholder("player", target.name());
                    mutes.remove(target.uuid());
                    if (mute == null) {
                        plugin.messages().send(sender, "unmute-not-muted", player);
                        return;
                    }
                    plugin.messages().send(sender, "unmute-done", player);
                    announce(sender, "unmute-staff-broadcast", Messages.placeholder("staff", nameOf(sender)), player);
                    Player online = plugin.getServer().getPlayer(target.uuid());
                    if (online != null && online != sender) {
                        plugin.messages().send(online, "unmute-notify");
                    }
                    plugin.getLogger().info("Mute #" + mute.id() + " lifted by " + nameOf(sender) + " (" + target.name()
                            + ")" + (reason == null ? "" : ": " + reason));
                })
                .exceptionally(error -> fail(sender, "unmute", error));
    }

    void record(CommandSender sender, Target target) {
        repository.record(target.uuid(), decay, WARNING_LINES, MUTE_LINES).thenAccept(record -> {
            TagResolver player = Messages.placeholder("player", target.name());
            if (record.warnings().isEmpty() && record.mutes().isEmpty()) {
                plugin.messages().send(sender, "warnings-none", player);
                return;
            }
            Instant now = Instant.now();
            plugin.messages().send(sender, "warnings-header", player,
                    Messages.placeholder("live", String.valueOf(record.live())),
                    Messages.placeholder("max", String.valueOf(threshold)),
                    Messages.placeholder("decay", Durations.format(decay)),
                    Messages.placeholder("count", String.valueOf(record.warningTotal())));
            for (Warning warning : record.warnings()) {
                sender.sendMessage(plugin.messages().render("warnings-line",
                        Messages.placeholder("id", String.valueOf(warning.id())),
                        Messages.placeholder("date", DATE.format(warning.issuedAt())),
                        Messages.placeholder("source", warning.source().toLowerCase(Locale.ROOT)),
                        Messages.placeholder("word", warning.word()),
                        Messages.placeholder("message", warning.content()),
                        Placeholder.component("status", warningStatus(warning, now))));
            }
            if (record.warningTotal() > record.warnings().size()) {
                plugin.messages().send(sender, "warnings-more",
                        Messages.placeholder("count", String.valueOf(record.warningTotal() - record.warnings().size())));
            }
            if (record.mutes().isEmpty()) {
                return;
            }
            plugin.messages().send(sender, "warnings-mutes-header",
                    Messages.placeholder("count", String.valueOf(record.muteTotal())));
            for (Mute mute : record.mutes()) {
                sender.sendMessage(plugin.messages().render("warnings-mute-line",
                        Messages.placeholder("id", String.valueOf(mute.id())),
                        Messages.placeholder("date", DATE.format(mute.issuedAt())),
                        Messages.placeholder("time", lengthText(mute)),
                        Messages.placeholder("staff", mute.staffName()),
                        Messages.placeholder("reason", mute.reason()),
                        Placeholder.component("status", muteStatus(mute, now))));
            }
        }).exceptionally(error -> fail(sender, "warnings", error));
    }

    // --- rendering ---

    private Component warningStatus(Warning warning, Instant now) {
        if (warning.muteId() != null) {
            return plugin.messages().render("warnings-used", Messages.placeholder("id", String.valueOf(warning.muteId())));
        }
        return warning.issuedAt().plus(decay).isAfter(now)
                ? plugin.messages().render("warnings-live") : plugin.messages().render("warnings-decayed");
    }

    private Component muteStatus(Mute mute, Instant now) {
        if (mute.active(now)) {
            return plugin.messages().render("mute-status-active", Messages.placeholder("time", timeLeft(mute)));
        }
        if (mute.liftKind() == null) {
            return plugin.messages().render("mute-status-expired");
        }
        return switch (mute.liftKind()) {
            case "MANUAL" -> plugin.messages().render("mute-status-unmuted", Messages.placeholder("by", mute.liftedByName()));
            case "REPLACED" -> plugin.messages().render("mute-status-replaced");
            default -> plugin.messages().render("mute-status-expired");
        };
    }

    private static String timeLeft(Mute mute) {
        return Durations.format(Duration.between(Instant.now(), mute.expiresAt()));
    }

    private static String lengthText(Mute mute) {
        return Durations.format(Duration.between(mute.issuedAt(), mute.expiresAt()));
    }

    private void announce(CommandSender issuer, String key, TagResolver... resolvers) {
        for (Player staff : plugin.getServer().getOnlinePlayers()) {
            if (staff != issuer && staff.hasPermission(STAFF_CHAT)) {
                plugin.messages().send(staff, key, resolvers);
            }
        }
    }

    private Void fail(CommandSender sender, String what, Throwable error) {
        plugin.messages().send(sender, "mute-failed");
        plugin.getLogger().warning("Mute " + what + " failed: " + error.getMessage());
        return null;
    }

    private static UUID uuidOf(CommandSender sender) {
        return sender instanceof Player player ? player.getUniqueId() : null;
    }

    private static String nameOf(CommandSender sender) {
        return sender instanceof Player player ? player.getName() : CONSOLE;
    }
}
