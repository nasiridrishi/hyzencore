package com.hyzensmp.core.module.scoreboard;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.module.coins.CoinsModule;
import com.hyzensmp.core.module.combat.CombatModule;
import com.hyzensmp.core.module.economy.EconomyModule;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.settings.Setting;
import com.hyzensmp.core.util.Schedulers;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.luckperms.api.LuckPerms;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.scoreboard.Criteria;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Sidebar scoreboard. Answers the one question the chat commands could not answer at a glance:
 * how much money do I have.
 *
 * <p>Lines are config text with placeholders, so they can be reworded without a rebuild.
 *
 * <p><b>Not Folia-safe.</b> Folia has no scoreboard API, so this module checks for one and
 * disables itself rather than throwing, keeping the documented Folia rollback usable.
 */
public final class ScoreboardModule implements Module, Listener {

    /** Sidebars render at most 15 rows; anything past that is silently dropped by the client. */
    private static final int MAX_LINES = 15;

    private final MiniMessage mini = MiniMessage.miniMessage();

    private HyzenCore plugin;
    private EconomyService economy;
    private LuckPerms luckPerms;
    private List<String> lines;
    private String title;
    private Set<String> disabledWorlds;
    private final Map<UUID, BossBar> bossBars = new ConcurrentHashMap<>();

    @Override
    public String id() {
        return "scoreboard";
    }

    @Override
    public void onEnable(HyzenCore plugin) throws Exception {
        this.plugin = plugin;

        if (plugin.getServer().getScoreboardManager() == null) {
            throw new IllegalStateException("no scoreboard API on this server (Folia?); scoreboard disabled");
        }

        this.title = plugin.getConfig().getString("modules.scoreboard.title", "<white><player>");
        this.lines = plugin.getConfig().getStringList("modules.scoreboard.lines");
        if (lines.size() > MAX_LINES) {
            plugin.getLogger().warning("scoreboard.lines has " + lines.size() + " entries; only the first " + MAX_LINES + " render.");
            this.lines = lines.subList(0, MAX_LINES);
        }
        this.disabledWorlds = plugin.getConfig().getStringList("modules.scoreboard.disabled-worlds").stream()
                .map(s -> s.toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());

        if (plugin.modules().get("economy") instanceof EconomyModule economyModule) {
            this.economy = economyModule.economy();
        }

        RegisteredServiceProvider<LuckPerms> provider =
                plugin.getServer().getServicesManager().getRegistration(LuckPerms.class);
        if (provider != null) {
            this.luckPerms = provider.getProvider();
        }

        plugin.getServer().getPluginManager().registerEvents(this, plugin);

        long period = Math.max(10L, plugin.getConfig().getLong("modules.scoreboard.update-ticks", 20L));
        Schedulers.globalTimer(plugin, this::refreshAll, period, period);

        for (Player player : plugin.getServer().getOnlinePlayers()) {
            apply(player);
        }
    }

    @Override
    public void onDisable(HyzenCore plugin) {
        if (plugin.getServer().getScoreboardManager() == null) {
            return;
        }
        Scoreboard main = plugin.getServer().getScoreboardManager().getMainScoreboard();
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            hideBossBar(player);
            player.setScoreboard(main);
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        apply(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        bossBars.remove(event.getPlayer().getUniqueId());
    }

    private void refreshAll() {
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            apply(player);
        }
    }

    /** Redraws one player now, so a changed position shows without waiting for the next tick. */
    public void refresh(Player player) {
        apply(player);
    }

    private void apply(Player player) {
        if (disabledWorlds.contains(player.getWorld().getName().toLowerCase(Locale.ROOT))) {
            hideBossBar(player);
            player.setScoreboard(plugin.getServer().getScoreboardManager().getMainScoreboard());
            return;
        }
        ScoreboardPosition position = ScoreboardPosition.of(plugin.settings().get(player.getUniqueId(), Setting.SCOREBOARD));
        if (position != ScoreboardPosition.BOSSBAR) {
            hideBossBar(player);
        }
        if (position != ScoreboardPosition.SIDEBAR) {
            hideSidebar(player);
        }
        switch (position) {
            case SIDEBAR -> sidebar(player);
            case BOSSBAR -> bossBar(player);
            case ACTIONBAR -> {
                // The combat countdown owns the action bar while a player is tagged.
                if (!(plugin.modules().get("combat") instanceof CombatModule combat) || !combat.isTagged(player.getUniqueId())) {
                    player.sendActionBar(compact(player));
                }
            }
            case OFF -> { }
        }
    }

    private void bossBar(Player player) {
        Component text = compact(player);
        BossBar bar = bossBars.get(player.getUniqueId());
        if (bar == null) {
            bar = BossBar.bossBar(text, 1.0f, BossBar.Color.WHITE, BossBar.Overlay.PROGRESS);
            bossBars.put(player.getUniqueId(), bar);
            player.showBossBar(bar);
        } else {
            bar.name(text);
        }
    }

    private void hideBossBar(Player player) {
        BossBar bar = bossBars.remove(player.getUniqueId());
        if (bar != null) {
            player.hideBossBar(bar);
        }
    }

    private void hideSidebar(Player player) {
        Scoreboard board = player.getScoreboard();
        Objective objective = board.getObjective("hyzen");
        if (objective != null && board != plugin.getServer().getScoreboardManager().getMainScoreboard()) {
            objective.unregister();
        }
    }

    /** The configured lines on one row, for the places that only have room for one. */
    private Component compact(Player player) {
        if (lines.isEmpty()) {
            return render(title, player);
        }
        List<Component> parts = new ArrayList<>(lines.size());
        for (String line : lines) {
            parts.add(render(line, player));
        }
        return Component.join(JoinConfiguration.separator(Component.text("   ")), parts);
    }

    private void sidebar(Player player) {
        Scoreboard board = player.getScoreboard();
        Objective objective = board.getObjective("hyzen");

        // A player on the shared main scoreboard has no board of their own yet. Writing to the main
        // board would show one player's balance to everyone, so give them a private one first.
        if (objective == null || board == plugin.getServer().getScoreboardManager().getMainScoreboard()) {
            board = plugin.getServer().getScoreboardManager().getNewScoreboard();
            objective = board.registerNewObjective("hyzen", Criteria.DUMMY, render(title, player));
            objective.setDisplaySlot(DisplaySlot.SIDEBAR);
            player.setScoreboard(board);
        }

        objective.displayName(render(title, player));

        for (int i = 0; i < lines.size(); i++) {
            // Scores are keyed by a string, and duplicate keys collapse into one row. Each row
            // therefore gets a unique invisible key and carries its visible text as a team prefix,
            // which also lets the text change without removing and re-adding the row (that flickers).
            String key = entryKey(i);
            Team team = board.getTeam("hz" + i);
            if (team == null) {
                team = board.registerNewTeam("hz" + i);
                team.addEntry(key);
            }
            team.prefix(render(lines.get(i), player));
            objective.getScore(key).setScore(lines.size() - i);
        }
    }

    /** Unique, zero-width row key: a colour code renders as nothing but still distinguishes rows. */
    private String entryKey(int index) {
        return "§" + "0123456789abcdef".charAt(index % 16) + "§r";
    }

    private Component render(String line, Player player) {
        return mini.deserialize(line,
                Placeholder.unparsed("player", player.getName()),
                Placeholder.component("rank", rankOf(player)),
                Placeholder.unparsed("balance", balanceOf(player)),
                Placeholder.unparsed("coins", coinsOf(player)),
                Placeholder.unparsed("online", String.valueOf(visibleOnline(player))),
                Placeholder.unparsed("max", String.valueOf(plugin.getServer().getMaxPlayers())),
                Placeholder.unparsed("world", player.getWorld().getName()));
    }

    /** Vanished staff are not counted for viewers they are hidden from. */
    private long visibleOnline(Player viewer) {
        return plugin.getServer().getOnlinePlayers().stream().filter(viewer::canSee).count();
    }

    private String balanceOf(Player player) {
        return economy == null ? "-" : economy.format(economy.balance(player.getUniqueId()));
    }

    // Looked up per render: the coins module enables after this one.
    private String coinsOf(Player player) {
        return plugin.modules().get("coins") instanceof CoinsModule coins && coins.ready()
                ? coins.format(coins.balance(player.getUniqueId())) : "-";
    }

    private Component rankOf(Player player) {
        if (luckPerms == null) {
            return Component.empty();
        }
        String prefix = luckPerms.getPlayerAdapter(Player.class).getMetaData(player).getPrefix();
        return (prefix == null || prefix.isEmpty()) ? Component.empty() : mini.deserialize(prefix);
    }
}
