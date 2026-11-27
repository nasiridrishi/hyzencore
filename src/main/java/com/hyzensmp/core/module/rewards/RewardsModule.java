package com.hyzensmp.core.module.rewards;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.module.economy.EconomyModule;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.module.homes.HomesModule;
import com.hyzensmp.core.module.rewards.RewardSettings.Goal;
import com.hyzensmp.core.module.rewards.RewardSettings.GoalType;
import com.hyzensmp.core.module.rewards.RewardSettings.Milestone;
import com.hyzensmp.core.module.rewards.RewardSettings.SaleMilestone;
import com.hyzensmp.core.module.shop.ShopModule;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.Statistic;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/** /daily and its streak, playtime milestones, the starter kit and goals, and the new-player sale bonus. */
public final class RewardsModule implements Module, Listener {

    public enum KitResult { GIVEN, WAITING, ALREADY, UNAVAILABLE }

    static final String STARTER_KIT = "starter-kit";
    static final String DAILY_PERMISSION = "hyzen.rewards.daily";
    private static final long REMIND_DELAY_TICKS = 60L;
    private static final int TICKS_PER_MINUTE = 1200;

    private HyzenCore plugin;
    private EconomyService economy;
    private ShopModule shop;
    private RewardStore store;
    private volatile FileConfiguration loadedFrom;
    private volatile RewardSettings settings;

    private final Map<UUID, RewardState> states = new ConcurrentHashMap<>();
    private final Set<String> inflight = ConcurrentHashMap.newKeySet();
    private final Set<String> nagged = ConcurrentHashMap.newKeySet();
    private final Set<UUID> kitOwed = ConcurrentHashMap.newKeySet();

    @Override
    public String id() {
        return "rewards";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        new DailyCommand(plugin, this).register("daily");
        if (plugin.database() == null) {
            plugin.getLogger().warning("Rewards need storage.type: postgres; /daily, the starter kit and goals are off.");
            return;
        }
        if (!(plugin.modules().get("economy") instanceof EconomyModule economyModule)) {
            plugin.getLogger().warning("Rewards disabled: the economy module is not active.");
            return;
        }
        this.economy = economyModule.economy();
        this.shop = plugin.modules().get("shop") instanceof ShopModule module ? module : null;
        if (shop == null || !shop.salesLogged()) {
            plugin.getLogger().warning("Rewards: the shop is off, so the sell goal and the new-player bonus never trigger.");
        } else {
            shop.onSale(this::sold);
        }
        this.store = new RewardStore(plugin.database(), economy);
        RewardSettings loaded = settings();
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        long period = 20L * loaded.checkSeconds();
        Schedulers.globalTimer(plugin, this::tickAll, period, period);
        for (Player online : Bukkit.getOnlinePlayers()) {
            load(online, false);
        }
        BigDecimal bonus = loaded.saleMilestones().stream().map(SaleMilestone::bonus).reduce(BigDecimal.ZERO, BigDecimal::add);
        plugin.getLogger().info("Rewards: " + loaded.daily().size() + "-day daily cycle, " + loaded.playtime().size()
                + " playtime milestone(s), " + loaded.goals().size() + " starter goal(s), new-player bonus up to "
                + economy.format(bonus) + " within " + loaded.bonusWindowMinutes() + " min.");
        if (loaded.clockOffsetHours() != 0) {
            plugin.getLogger().warning("Rewards: clock-offset-hours is " + loaded.clockOffsetHours() + ". That is for tests only.");
        }
    }

    @Override
    public void onDisable(HyzenCore plugin) {
        states.clear();
        inflight.clear();
    }

    boolean active() {
        return store != null;
    }

    /** Re-read after /hyzencore reload, which swaps the config object rather than notifying modules. */
    RewardSettings settings() {
        FileConfiguration config = plugin.getConfig();
        if (config != loadedFrom) {
            synchronized (this) {
                if (config != loadedFrom) {
                    settings = RewardSettings.load(config, shop, plugin.getLogger());
                    loadedFrom = config;
                }
            }
        }
        return settings;
    }

    EconomyService economy() {
        return economy;
    }

    RewardStore store() {
        return store;
    }

    RewardState state(Player player) {
        RewardState state = states.get(player.getUniqueId());
        return state != null && state.loaded ? state : null;
    }

    static int playedMinutes(Player player) {
        return player.getStatistic(Statistic.PLAY_ONE_MINUTE) / TICKS_PER_MINUTE;
    }

    // --- join / quit ---

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        load(player, player.hasPlayedBefore());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        states.remove(id);
        nagged.removeIf(key -> key.startsWith(id + "|"));
    }

    private void load(Player player, boolean remind) {
        UUID id = player.getUniqueId();
        store.load(id).whenComplete((fresh, error) -> {
            if (error != null) {
                plugin.getLogger().warning("Rewards: could not load " + player.getName() + ": " + error.getMessage());
                return;
            }
            if (!player.isOnline()) {
                return;
            }
            states.merge(id, fresh, (old, loaded) -> {
                loaded.claimed.addAll(old.claimed);
                return loaded;
            });
            if (remind) {
                Schedulers.entityLater(plugin, player, () -> remind(player), () -> { }, REMIND_DELAY_TICKS);
            }
        });
    }

    private void remind(Player player) {
        RewardSettings s = settings();
        RewardState state = state(player);
        if (!s.remindOnJoin() || s.daily().isEmpty() || state == null || state.claimedOn(s.today())
                || !player.hasPermission(DAILY_PERMISSION)) {
            return;
        }
        plugin.messages().send(player, "rewards-daily-ready",
                Messages.placeholder("day", String.valueOf(state.nextStreakDay(s.today()))));
    }

    // --- starter kit and goals (G2) ---

    /** Decided on the landing thread, so the kit is in the inventory before the player can act. */
    public KitResult starterKit(Player player) {
        if (!active()) {
            return KitResult.UNAVAILABLE;
        }
        UUID id = player.getUniqueId();
        RewardState state = states.computeIfAbsent(id, k -> new RewardState());
        if (state.claimed.contains(STARTER_KIT)) {
            kitOwed.remove(id);
            return KitResult.ALREADY;
        }
        Reward kit = settings().starterKit();
        List<ItemStack> stacks = kit.stacks();
        if (!Delivery.fits(player.getInventory(), stacks)) {
            kitOwed.add(id);
            return KitResult.WAITING;
        }
        try {
            if (!store.claimOnceNow(id, STARTER_KIT, kit)) {
                state.claimed.add(STARTER_KIT);
                kitOwed.remove(id);
                return KitResult.ALREADY;
            }
        } catch (SQLException failed) {
            plugin.getLogger().warning("Rewards: could not record " + player.getName() + "'s starter kit: " + failed.getMessage());
            return KitResult.UNAVAILABLE;
        }
        state.claimed.add(STARTER_KIT);
        kitOwed.remove(id);
        Delivery.give(player, stacks, plugin.getLogger());
        return KitResult.GIVEN;
    }

    /** The kit line and the first goal, sent under the welcome guide. */
    public void introduce(Player player, KitResult kit) {
        if (kit == KitResult.WAITING) {
            plugin.messages().send(player, "rewards-waiting", Messages.placeholder("what", "starter kit"));
            return;
        }
        if (kit != KitResult.GIVEN) {
            return;
        }
        Reward reward = settings().starterKit();
        if (!reward.items().isEmpty()) {
            plugin.messages().send(player, "rewards-kit-given", Messages.placeholder("items", reward.describe(economy)));
        }
        RewardState state = states.get(player.getUniqueId());
        Goal first = state == null ? null : activeGoal(state);
        if (first != null) {
            announce(player, state, first, "rewards-goal-first");
        }
    }

    Goal activeGoal(RewardState state) {
        if (!state.claimed.contains(STARTER_KIT)) {
            return null;
        }
        for (Goal goal : settings().goals()) {
            if (!state.claimed.contains(goal.key())) {
                return goal;
            }
        }
        return null;
    }

    int goalNumber(Goal goal) {
        return settings().goals().indexOf(goal) + 1;
    }

    private void announce(Player player, RewardState state, Goal goal, String key) {
        plugin.messages().send(player, key, goalText(goal), Messages.placeholder("reward", goal.reward().describe(economy)));
        if (met(player, state, goal)) {
            complete(player, goal);
        }
    }

    TagResolver goalText(Goal goal) {
        return Placeholder.parsed("goal", goal.text());
    }

    private boolean met(Player player, RewardState state, Goal goal) {
        return switch (goal.type()) {
            case SETHOME -> plugin.modules().get("homes") instanceof HomesModule homes && !homes.homes(player).isEmpty();
            case SELL -> state.sold.signum() > 0;
            case DAILY -> state.lastDay != null;
        };
    }

    private void progress(Player player, GoalType type) {
        RewardState state = state(player);
        Goal goal = state == null ? null : activeGoal(state);
        if (goal != null && goal.type() == type && met(player, state, goal)) {
            complete(player, goal);
        }
    }

    private void complete(Player player, Goal goal) {
        grant(player, goal.key(), goal.reward(), "goal reward", () -> {
            plugin.messages().send(player, "rewards-goal-done", goalText(goal),
                    Messages.placeholder("reward", goal.reward().describe(economy)));
            RewardState state = states.get(player.getUniqueId());
            Goal next = state == null ? null : activeGoal(state);
            if (next != null) {
                announce(player, state, next, "rewards-goal-next");
            } else {
                plugin.messages().send(player, "rewards-goals-finished");
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        String root = event.getMessage().substring(1).split(" ", 2)[0].toLowerCase(Locale.ROOT);
        if (root.equals("sethome") || root.endsWith(":sethome")) {
            Player player = event.getPlayer();
            Schedulers.entityLater(plugin, player, () -> progress(player, GoalType.SETHOME), () -> { }, 1L);
        }
    }

    // --- new-player sale bonus (G1) ---

    private void sold(Player player, BigDecimal total) {
        RewardState state = state(player);
        if (state == null) {
            return;
        }
        state.sold = state.sold.add(total);
        progress(player, GoalType.SELL);
        RewardSettings s = settings();
        List<SaleMilestone> open = s.saleMilestones().stream().filter(m -> !state.claimed.contains(m.key())).toList();
        if (open.isEmpty() || playedMinutes(player) >= s.bonusWindowMinutes()) {
            return;
        }
        UUID id = player.getUniqueId();
        store.saleBonus(id, open).whenComplete((result, error) -> Schedulers.entity(plugin, player, () -> {
            if (error != null) {
                plugin.getLogger().warning("Rewards: new-player bonus check failed for " + player.getName() + ": " + error.getMessage());
                return;
            }
            state.sold = result.sold();
            open.stream().filter(m -> result.sold().compareTo(m.earned()) >= 0).forEach(m -> state.claimed.add(m.key()));
            for (SaleMilestone paid : result.paid()) {
                plugin.messages().send(player, "rewards-sale-bonus",
                        Messages.placeholder("bonus", economy.format(paid.bonus())),
                        Messages.placeholder("earned", economy.format(paid.earned())));
            }
            if (!result.paid().isEmpty()) {
                economy.refresh(id);
            }
        }, () -> { }));
    }

    // --- daily (G3) ---

    void claimDaily(Player player, Runnable after) {
        RewardSettings s = settings();
        RewardState state = state(player);
        if (s.daily().isEmpty()) {
            plugin.messages().send(player, "rewards-daily-off");
            return;
        }
        if (state == null) {
            plugin.messages().send(player, "rewards-loading");
            return;
        }
        LocalDate today = s.today();
        if (state.claimedOn(today)) {
            sendAlready(player, s);
            return;
        }
        List<ItemStack> expected = s.dailyFor(state.nextStreakDay(today)).stacks();
        if (!Delivery.fits(player.getInventory(), expected)) {
            plugin.messages().send(player, "rewards-no-room", Messages.placeholder("slots", String.valueOf(expected.size())));
            return;
        }
        UUID id = player.getUniqueId();
        String flight = id + "|daily";
        if (!inflight.add(flight)) {
            return;
        }
        store.claimDaily(id, today, s).whenComplete((result, error) -> onPlayer(player, () -> {
            inflight.remove(flight);
            if (error != null) {
                plugin.getLogger().warning("Rewards: daily claim failed for " + player.getName() + ": " + error.getMessage());
                plugin.messages().send(player, "rewards-unavailable");
                after.run();
                return;
            }
            state.streak = result.streak();
            state.best = result.best();
            state.lastDay = result.lastDay();
            if (!result.claimed()) {
                sendAlready(player, s);
                after.run();
                return;
            }
            Delivery.give(player, result.reward().stacks(), plugin.getLogger());
            if (result.reward().paysMoney()) {
                economy.refresh(id);
            }
            if (result.reset()) {
                plugin.messages().send(player, "rewards-daily-reset");
            }
            plugin.messages().send(player, "rewards-daily-claimed",
                    Messages.placeholder("day", String.valueOf(result.streak())),
                    Messages.placeholder("reward", result.reward().describe(economy)));
            plugin.messages().send(player, "rewards-daily-next",
                    Messages.placeholder("time", duration(s.untilTomorrow())),
                    Messages.placeholder("reward", s.dailyFor(result.streak() + 1).describe(economy)));
            progress(player, GoalType.DAILY);
            after.run();
        }, () -> {
            inflight.remove(flight);
            if (error == null && result.claimed()) {
                takeBack(player, "their daily reward", result.reward(), store.unclaimDaily(id, result));
            }
        }));
    }

    /** A player already gone when this queues gets neither callback from Paper, so {@code gone} runs here. */
    private void onPlayer(Player player, Runnable task, Runnable gone) {
        if (!Schedulers.entity(plugin, player, task, gone)) {
            gone.run();
        }
    }

    private void takeBack(Player player, String what, Reward reward, CompletableFuture<Void> undo) {
        String name = player.getName();
        UUID id = player.getUniqueId();
        undo.whenComplete((ignored, error) -> {
            if (error != null) {
                plugin.getLogger().warning("Rewards: " + name + " left before " + what + " arrived and it could not be taken back: "
                        + reward.audit() + " (" + error.getMessage() + ")");
                return;
            }
            plugin.getLogger().info("Rewards: " + name + " left before " + what + " arrived, so it was taken back to claim again.");
            if (states.containsKey(id)) {
                store.load(id).thenAccept(fresh -> states.computeIfPresent(id, (key, old) -> fresh));
            }
        });
    }

    private void sendAlready(Player player, RewardSettings s) {
        plugin.messages().send(player, "rewards-daily-already", Messages.placeholder("time", duration(s.untilTomorrow())));
    }

    // --- playtime (G3) and retries ---

    private void tickAll() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            Schedulers.entity(plugin, player, () -> tick(player), () -> { });
        }
    }

    private void tick(Player player) {
        RewardState state = state(player);
        if (state == null) {
            return;
        }
        if (kitOwed.contains(player.getUniqueId()) && starterKit(player) == KitResult.GIVEN) {
            introduce(player, KitResult.GIVEN);
        }
        Goal goal = activeGoal(state);
        if (goal != null && met(player, state, goal)) {
            complete(player, goal);
        }
        checkPlaytime(player);
    }

    void checkPlaytime(Player player) {
        RewardState state = state(player);
        if (state == null) {
            return;
        }
        int minutes = playedMinutes(player);
        for (Milestone milestone : settings().playtime()) {
            if (minutes >= milestone.minutes() && !state.claimed.contains(milestone.key())) {
                String time = minutes(milestone.minutes());
                grant(player, milestone.key(), milestone.reward(), time + " playtime reward", () ->
                        plugin.messages().send(player, "rewards-playtime", Messages.placeholder("time", time),
                                Messages.placeholder("reward", milestone.reward().describe(economy))));
            }
        }
    }

    /** One claim per key, ever. Waits rather than drops when the inventory is full, and says so once. */
    private void grant(Player player, String key, Reward reward, String what, Runnable onGranted) {
        UUID id = player.getUniqueId();
        RewardState state = state(player);
        String flight = id + "|" + key;
        if (state == null || state.claimed.contains(key) || !inflight.add(flight)) {
            return;
        }
        List<ItemStack> stacks = reward.stacks();
        if (!Delivery.fits(player.getInventory(), stacks)) {
            inflight.remove(flight);
            if (nagged.add(flight)) {
                plugin.messages().send(player, "rewards-waiting", Messages.placeholder("what", what));
            }
            return;
        }
        store.claimOnce(id, key, reward).whenComplete((granted, error) -> onPlayer(player, () -> {
            inflight.remove(flight);
            if (error != null) {
                plugin.getLogger().warning("Rewards: could not pay " + key + " to " + player.getName() + ": " + error.getMessage());
                return;
            }
            state.claimed.add(key);
            nagged.remove(flight);
            if (granted) {
                Delivery.give(player, stacks, plugin.getLogger());
                if (reward.paysMoney()) {
                    economy.refresh(id);
                }
                onGranted.run();
            }
        }, () -> {
            inflight.remove(flight);
            if (error == null && granted && !stacks.isEmpty()) {
                takeBack(player, key, reward, store.unclaim(id, key, reward));
            }
        }));
    }

    // --- formatting ---

    static String duration(Duration duration) {
        return minutes((int) Math.max(1, (duration.toSeconds() + 59) / 60));
    }

    static String minutes(int total) {
        int hours = total / 60;
        int minutes = total % 60;
        if (hours == 0) {
            return minutes + "m";
        }
        return minutes == 0 ? hours + "h" : hours + "h " + minutes + "m";
    }
}
