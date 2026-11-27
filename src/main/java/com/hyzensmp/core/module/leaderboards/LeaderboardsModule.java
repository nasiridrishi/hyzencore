package com.hyzensmp.core.module.leaderboards;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.module.economy.EconomyModule;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.module.staff.StaffModule;
import com.hyzensmp.core.storage.Database;
import com.hyzensmp.core.storage.SqlFunction;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** G4 (#48): money, kills, mob kills and playtime boards, each daily, weekly, monthly and all time. Live since G4b (#162). */
public final class LeaderboardsModule implements Module, Listener {

    public static final String ADMIN = "hyzen.leaderboards.admin";

    record Rolled(Period period, Map<Category, List<Boards.Entry>> top) { }

    private record Outcome(Boards boards, Map<Period, LeaderboardStore.PeriodState> periods, List<Rolled> rolled) { }

    private final LeaderboardStore store = new LeaderboardStore();
    private final Map<Period, String> keys = new ConcurrentHashMap<>();
    /** Held from enable until the first load lands, so the timer cannot race it. */
    private final AtomicBoolean busy = new AtomicBoolean(true);

    private HyzenCore plugin;
    private Database database;
    private EconomyService economy;
    private StaffModule staff;
    private String exemptPermission;
    private boolean hideVanished;
    private long refreshMillis;
    private long playtimeMillis;
    private long lastPlaytime;
    private boolean announce;
    private int announcePlaces;
    private int keepResults;
    private Category defaultCategory;
    private Period defaultPeriod;
    private Runnable unregisterPlaceholders = () -> { };
    private Runnable unsubscribeEconomy = () -> { };

    private volatile Boards boards = Boards.EMPTY;
    private volatile long lastRefresh;
    private volatile boolean loaded;
    private final Object swap = new Object();
    private final Set<UUID> moneyDirty = ConcurrentHashMap.newKeySet();
    private final Set<UUID> statsDirty = ConcurrentHashMap.newKeySet();
    /** Balances changed since the running sweep sampled, re-applied over its result. */
    private volatile Set<UUID> touchedMoney = ConcurrentHashMap.newKeySet();
    private final Set<LeaderboardMenu> menus = ConcurrentHashMap.newKeySet();
    private CompletableFuture<?> tail = CompletableFuture.completedFuture(null);

    @Override
    public String id() {
        return "leaderboards";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        this.database = plugin.database();
        if (database == null) {
            throw new IllegalStateException("leaderboards need storage.type: postgres");
        }
        String base = "modules.leaderboards.";
        this.exemptPermission = plugin.getConfig().getString(base + "exclude.permission", "hyzen.leaderboards.exempt").trim();
        this.hideVanished = plugin.getConfig().getBoolean(base + "exclude.vanished", true);
        this.refreshMillis = Math.max(10L, plugin.getConfig().getLong(base + "refresh-seconds", 60L)) * 1000L;
        this.playtimeMillis = Math.max(1L, plugin.getConfig().getLong(base + "playtime-seconds", 5L)) * 1000L;
        this.announce = plugin.getConfig().getBoolean(base + "announce-winners.enabled", true);
        this.announcePlaces = Math.max(1, plugin.getConfig().getInt(base + "announce-winners.places", 3));
        this.keepResults = Math.max(1, plugin.getConfig().getInt(base + "results-kept", 10));
        Category category = Category.of(plugin.getConfig().getString(base + "default-category", "money"));
        this.defaultCategory = category == null ? Category.MONEY : category;
        Period period = Period.of(plugin.getConfig().getString(base + "default-period", "daily"));
        this.defaultPeriod = period == null ? Period.DAILY : period;
        if (offsetSeconds() != 0) {
            plugin.getLogger().warning("Leaderboards clock is offset by " + offsetSeconds() + "s (test servers only).");
        }

        if (plugin.modules().get("economy") instanceof EconomyModule module) {
            this.economy = module.economy();
            this.unsubscribeEconomy = economy.onChange(this::moneyChanged);
        }
        if (plugin.modules().get("staff") instanceof StaffModule module) {
            this.staff = module;
        }

        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        new LeaderboardCommand(plugin, this).register("leaderboard");
        if (plugin.getServer().getPluginManager().getPlugin("PlaceholderAPI") != null) {
            this.unregisterPlaceholders = LeaderboardExpansion.register(plugin, this);
        }

        List<LeaderboardStore.Sample> online = sampleOnline();
        Set<UUID> onlineIds = new HashSet<>();
        online.forEach(sample -> onlineIds.add(sample.uuid()));
        List<World> worlds = plugin.getServer().getWorlds();
        Path statsDir = worlds.isEmpty() ? null : StatsFiles.locate(worlds.getFirst().getWorldFolder().toPath());
        Schedulers.async(plugin, () -> startup(online, onlineIds, statsDir));
        Schedulers.globalTimer(plugin, this::tick, 20L, 20L);
        Schedulers.globalTimer(plugin, this::live, 10L, 10L);
    }

    @Override
    public void onDisable(HyzenCore plugin) {
        unregisterPlaceholders.run();
        unsubscribeEconomy.run();
        if (database == null) {
            return;
        }
        List<LeaderboardStore.Sample> online = sampleOnline();
        try {
            database.blocking(connection -> {
                store.write(connection, online);
                return null;
            });
        } catch (SQLException failed) {
            plugin.getLogger().warning("Leaderboards: could not save online players' stats at shutdown: " + failed.getMessage());
        }
    }

    // --- loading and refreshing ---

    private void startup(List<LeaderboardStore.Sample> online, Set<UUID> onlineIds, Path statsDir) {
        Map<UUID, long[]> files = StatsFiles.read(statsDir, plugin.getLogger());
        if (statsDir == null) {
            plugin.getLogger().warning("Leaderboards: no vanilla stats folder found; offline players appear once they next join.");
        }
        Instant now = now();
        serial(connection -> {
            int fresh = store.backfill(connection, files, onlineIds);
            if (fresh > 0) {
                plugin.getLogger().info("Leaderboards: took " + fresh + " new player(s) from vanilla stats files.");
            }
            store.write(connection, online);
            Map<Period, LeaderboardStore.PeriodState> stored = store.periods(connection);
            List<Rolled> rolled = new ArrayList<>();
            for (Period period : Period.RESETTING) {
                LeaderboardStore.PeriodState state = stored.get(period);
                String key = period.key(now);
                if (state == null) {
                    store.rebase(connection, period, key, now);
                } else if (!state.key().equals(key)) {
                    rolled.add(roll(connection, period, state.key(), key, now, false));
                }
            }
            return outcome(connection, rolled);
        }).whenComplete((outcome, error) -> finish(outcome, error, null, null));
    }

    private void tick() {
        if (busy.get()) {
            return;
        }
        Instant now = now();
        Set<Period> due = EnumSet.noneOf(Period.class);
        for (Period period : Period.RESETTING) {
            String key = keys.get(period);
            if (key != null && !key.equals(period.key(now))) {
                due.add(period);
            }
        }
        if (!due.isEmpty() || System.currentTimeMillis() - lastRefresh >= refreshMillis) {
            refresh(due, false, null);
        }
    }

    /** Saves online players, rolls {@code rolling} over, and rebuilds every board. Call on the global thread. */
    boolean refresh(Set<Period> rolling, boolean forced, CommandSender notify) {
        if (!busy.compareAndSet(false, true)) {
            return false;
        }
        touchedMoney = ConcurrentHashMap.newKeySet();
        List<LeaderboardStore.Sample> samples = sampleOnline();
        Instant now = now();
        serial(connection -> {
            store.write(connection, samples);
            Map<Period, LeaderboardStore.PeriodState> stored = store.periods(connection);
            List<Rolled> rolled = new ArrayList<>();
            for (Period period : Period.RESETTING) {
                String key = period.key(now);
                LeaderboardStore.PeriodState state = stored.get(period);
                if (state == null) {
                    store.rebase(connection, period, key, now);
                } else if (rolling.contains(period)) {
                    rolled.add(roll(connection, period, state.key(), key, now, forced));
                }
            }
            return outcome(connection, rolled);
        }).whenComplete((outcome, error) -> finish(outcome, error, notify, forced ? rolling : null));
        return true;
    }

    private Rolled roll(Connection connection, Period period, String endingKey, String nextKey, Instant now, boolean forced)
            throws SQLException {
        Boards ending = compute(connection);
        Map<Category, List<Boards.Entry>> top = new EnumMap<>(Category.class);
        for (Category category : Category.values()) {
            List<Boards.Entry> entries = ending.get(category, period).entries();
            if (!entries.isEmpty()) {
                top.put(category, entries.subList(0, Math.min(keepResults, entries.size())));
            }
        }
        store.record(connection, period, endingKey, top, forced);
        store.rebase(connection, period, nextKey, now);
        plugin.getLogger().info("Leaderboards: " + period.id + " period " + endingKey + " ended"
                + (forced ? " (reset by command)" : "") + "; now " + nextKey + ".");
        return new Rolled(period, top);
    }

    private Boards compute(Connection connection) throws SQLException {
        BigDecimal start = economy == null ? BigDecimal.ZERO : economy.startingBalance();
        Set<UUID> hidden = hidesAnyone() ? store.exempt(connection) : Set.of();
        return Boards.compute(store.rows(connection), store.names(connection), hidden, start);
    }

    private Outcome outcome(Connection connection, List<Rolled> rolled) throws SQLException {
        return new Outcome(compute(connection), store.periods(connection), rolled);
    }

    private void finish(Outcome outcome, Throwable error, CommandSender notify, Set<Period> forced) {
        if (error != null) {
            lastRefresh = System.currentTimeMillis();
            busy.set(false);
            plugin.getLogger().warning("Leaderboards: refresh failed: " + error.getMessage());
            if (notify != null) {
                Schedulers.global(plugin, () -> plugin.messages().send(notify, "leaderboard-failed"));
            }
            return;
        }
        Set<UUID> touched = touchedMoney;
        // The swap and the re-apply share a tick, so a live change made mid-sweep never flickers back.
        Schedulers.global(plugin, () -> {
            Boards before;
            synchronized (swap) {
                before = boards;
                boards = outcome.boards();
                outcome.periods().forEach((period, state) -> keys.put(period, state.key()));
                loaded = true;
            }
            lastRefresh = System.currentTimeMillis();
            busy.set(false);
            moneyDirty.addAll(touched);
            markOnline();
            apply();
            redraw(before, boards);
            if (announce) {
                outcome.rolled().forEach(this::announce);
            }
            if (notify == null) {
                return;
            }
            if (forced == null) {
                plugin.messages().send(notify, "leaderboard-refreshed");
            } else {
                forced.forEach(period -> plugin.messages().send(notify, "leaderboard-reset-done",
                        Messages.placeholder("period", period.id)));
            }
        });
    }

    /** One transaction at a time, queued without holding a pooled connection while it waits. */
    private synchronized <T> CompletableFuture<T> serial(SqlFunction<Connection, T> work) {
        CompletableFuture<T> next = tail.handle((ignored, error) -> null).thenCompose(ignored -> database.transaction(work));
        tail = next;
        return next;
    }

    // --- live updates ---

    private void moneyChanged(UUID uuid) {
        moneyDirty.add(uuid);
        touchedMoney.add(uuid);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(EntityDeathEvent event) {
        Player killer = event.getEntity().getKiller();
        if (killer != null) {
            statsDirty.add(killer.getUniqueId());
        }
    }

    /** Every half second: dirty balances and kills, plus everyone's playtime on its own slower beat. */
    private void live() {
        if (!loaded) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastPlaytime >= playtimeMillis) {
            lastPlaytime = now;
            markOnline();
        }
        apply();
    }

    private void markOnline() {
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            statsDirty.add(player.getUniqueId());
        }
    }

    /** Folds the dirty players into the snapshot without touching Postgres. Call on the global thread. */
    private void apply() {
        if (moneyDirty.isEmpty() && statsDirty.isEmpty()) {
            return;
        }
        Set<UUID> money = drain(moneyDirty);
        Set<UUID> stats = drain(statsDirty);
        Set<UUID> players = new LinkedHashSet<>(money);
        players.addAll(stats);
        Boards before;
        Boards after;
        synchronized (swap) {
            before = boards;
            Map<Category, Map<UUID, Boards.Change>> changes = new EnumMap<>(Category.class);
            for (UUID uuid : players) {
                collect(before, uuid, plugin.getServer().getPlayer(uuid), money.contains(uuid), stats.contains(uuid), changes);
            }
            after = before.update(changes);
            boards = after;
        }
        redraw(before, after);
    }

    private static Set<UUID> drain(Set<UUID> dirty) {
        Set<UUID> out = new HashSet<>();
        for (Iterator<UUID> it = dirty.iterator(); it.hasNext(); ) {
            out.add(it.next());
            it.remove();
        }
        return out;
    }

    /** A category is only rewritten when its figure, the player's name or their exemption actually moved. */
    private void collect(Boards current, UUID uuid, Player online, boolean money, boolean stats,
                         Map<Category, Map<UUID, Boards.Change>> changes) {
        boolean hidden = online != null ? isExempt(online) : current.hidden(uuid);
        String name = online == null ? null : online.getName();
        boolean moved = hidden != current.hidden(uuid) || (name != null && !name.equals(current.name(uuid)));
        for (Category category : Category.values()) {
            Boards.Row old = current.row(category, uuid);
            BigDecimal value = old == null ? null : old.value();
            boolean fresh = category == Category.MONEY ? money && economy != null : stats && online != null;
            if (fresh) {
                value = category == Category.MONEY ? economy.recorded(uuid)
                        : BigDecimal.valueOf(online.getStatistic(category.statistic));
            }
            if (!moved && (!fresh || same(old, value))) {
                continue;
            }
            changes.computeIfAbsent(category, c -> new HashMap<>()).put(uuid, new Boards.Change(value, name, hidden));
        }
    }

    private static boolean same(Boards.Row old, BigDecimal value) {
        return old == null ? value == null : value != null && old.value().compareTo(value) == 0;
    }

    private void redraw(Boards before, Boards after) {
        if (before == after) {
            return;
        }
        for (LeaderboardMenu menu : menus) {
            if (before.get(menu.category(), menu.period()) != after.get(menu.category(), menu.period())) {
                Schedulers.entity(plugin, menu.viewer(), menu::redraw, () -> menus.remove(menu));
            }
        }
    }

    void opened(LeaderboardMenu menu) {
        menus.add(menu);
    }

    void closed(LeaderboardMenu menu) {
        menus.remove(menu);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        Boards before;
        Boards after;
        synchronized (swap) {
            before = boards;
            after = before;
            if (loaded) {
                Map<Category, Map<UUID, Boards.Change>> changes = new EnumMap<>(Category.class);
                collect(before, player.getUniqueId(), player, false, true, changes);
                after = before.update(changes);
                boards = after;
            }
        }
        redraw(before, after);
        LeaderboardStore.Sample sample = sample(event.getPlayer());
        serial(connection -> {
            store.write(connection, List.of(sample));
            return null;
        }).exceptionally(error -> {
            plugin.getLogger().warning("Leaderboards: could not save " + sample.name() + "'s stats: " + error.getMessage());
            return null;
        });
    }

    private void announce(Rolled rolled) {
        if (rolled.top().isEmpty()) {
            return;
        }
        List<CommandSender> audience = new ArrayList<>(plugin.getServer().getOnlinePlayers());
        audience.add(plugin.getServer().getConsoleSender());
        for (CommandSender target : audience) {
            plugin.messages().send(target, "leaderboard-winners-header", Messages.placeholder("period", rolled.period().label));
            for (Map.Entry<Category, List<Boards.Entry>> category : rolled.top().entrySet()) {
                StringBuilder winners = new StringBuilder();
                List<Boards.Entry> entries = category.getValue();
                for (int i = 0; i < Math.min(announcePlaces, entries.size()); i++) {
                    Boards.Entry entry = entries.get(i);
                    winners.append(i == 0 ? "" : ", ").append(i + 1).append(". ").append(name(entry))
                            .append(" ").append(format(category.getKey(), entry.value()));
                }
                plugin.messages().send(target, "leaderboard-winners-line",
                        Messages.placeholder("category", category.getKey().label),
                        Messages.placeholder("winners", winners.toString()));
            }
        }
    }

    // --- samples ---

    private List<LeaderboardStore.Sample> sampleOnline() {
        List<LeaderboardStore.Sample> out = new ArrayList<>();
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            out.add(sample(player));
        }
        return out;
    }

    private LeaderboardStore.Sample sample(Player player) {
        long[] values = new long[Category.STATS.length];
        for (int i = 0; i < values.length; i++) {
            values[i] = player.getStatistic(Category.STATS[i].statistic);
        }
        return new LeaderboardStore.Sample(player.getUniqueId(), player.getName(), isExempt(player), values);
    }

    boolean isExempt(Player player) {
        return (!exemptPermission.isEmpty() && player.hasPermission(exemptPermission))
                || (hideVanished && staff != null
                        && (staff.isVanished(player.getUniqueId()) || staff.quittingHidden(player.getUniqueId())));
    }

    private boolean hidesAnyone() {
        return !exemptPermission.isEmpty() || hideVanished;
    }

    // --- reads, for the menu, the command and placeholders ---

    Boards boards() {
        return boards;
    }

    Category defaultCategory() {
        return defaultCategory;
    }

    Period defaultPeriod() {
        return defaultPeriod;
    }

    String format(Category category, BigDecimal value) {
        return category.format(value, economy);
    }

    String name(Boards.Entry entry) {
        if (entry.name() != null) {
            return entry.name();
        }
        String known = Bukkit.getOfflinePlayer(entry.uuid()).getName();
        return known == null ? "Unknown" : known;
    }

    /** "5h 12m", or null for a board that never resets. */
    String resetsIn(Period period) {
        Instant now = now();
        Instant next = period.next(now);
        return next == null ? null : Category.duration(Math.max(1L, Duration.between(now, next).toSeconds()));
    }

    /** Whether {@code uuid} is kept off the boards. Live for online players, last known for offline ones. */
    public boolean hidden(UUID uuid) {
        Player online = plugin.getServer().getPlayer(uuid);
        return online != null ? isExempt(online) : boards.hidden(uuid);
    }

    private long offsetSeconds() {
        return plugin.getConfig().getLong("modules.leaderboards.test-clock-offset-seconds", 0L);
    }

    /** Shifted by test-clock-offset-seconds, read live, so a test can cross a boundary after a config reload. */
    Instant now() {
        return Instant.now().plusSeconds(offsetSeconds());
    }
}
