package com.hyzensmp.core.module.rewards;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.module.rewards.RewardSettings.Goal;
import com.hyzensmp.core.module.rewards.RewardSettings.Milestone;
import com.hyzensmp.core.module.rewards.RewardSettings.SaleMilestone;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import xyz.xenondevs.invui.gui.Gui;
import xyz.xenondevs.invui.gui.Structure;
import xyz.xenondevs.invui.item.Item;
import xyz.xenondevs.invui.item.ItemProvider;
import xyz.xenondevs.invui.item.ItemWrapper;
import xyz.xenondevs.invui.window.Window;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** {@code /daily}: today's reward, the streak, starter goals, the new-player bonus and playtime milestones. */
final class DailyMenu {

    private static final MiniMessage MINI = MiniMessage.miniMessage();
    private static final int MILESTONE_SLOTS = 7;

    private final HyzenCore plugin;
    private final RewardsModule module;
    private final Player player;
    private final EconomyService economy;
    private final List<Item> items = new ArrayList<>();

    DailyMenu(HyzenCore plugin, RewardsModule module, Player player) {
        this.plugin = plugin;
        this.module = module;
        this.player = player;
        this.economy = module.economy();
    }

    void open() {
        List<Milestone> milestones = module.settings().playtime();
        int shown = Math.min(MILESTONE_SLOTS, milestones.size());
        StringBuilder row = new StringBuilder();
        int pad = (9 - shown) / 2;
        for (int c = 0; c < 9; c++) {
            int index = c - pad;
            row.append(c == 0 ? "" : " ").append(index >= 0 && index < shown ? (char) ('1' + index) : '#');
        }
        Structure structure = new Structure("# # # # # # # # #", "# D # S # G # B #", row.toString())
                .addIngredient('#', Item.EMPTY)
                .addIngredient('D', item(this::daily, this::claim))
                .addIngredient('S', item(this::streak, null))
                .addIngredient('G', item(this::goal, null))
                .addIngredient('B', item(this::bonus, null));
        for (int i = 0; i < shown; i++) {
            Milestone milestone = milestones.get(i);
            structure.addIngredient((char) ('1' + i), item(() -> milestone(milestone), () -> {
                module.checkPlaytime(player);
                refresh();
            }));
        }
        Window.builder()
                .setUpperGui(Gui.of(structure))
                .setTitle(line(plugin.getConfig().getString("modules.rewards.menu-title", "<dark_gray>Daily rewards")))
                .setViewer(player)
                .build()
                .open();
    }

    private Item item(Supplier<ItemProvider> render, Runnable click) {
        Item.Builder<?> builder = Item.builder().setItemProvider(viewer -> render.get());
        if (click != null) {
            builder.addClickHandler(event -> click.run());
        }
        Item built = builder.build();
        items.add(built);
        return built;
    }

    private void refresh() {
        items.forEach(Item::notifyWindows);
    }

    private void claim() {
        module.claimDaily(player, this::refresh);
    }

    private RewardState state() {
        RewardState state = module.state(player);
        return state == null ? new RewardState() : state;
    }

    // --- renders ---

    private ItemProvider daily() {
        RewardSettings s = module.settings();
        if (s.daily().isEmpty()) {
            return ItemProvider.EMPTY;
        }
        RewardState state = state();
        LocalDate today = s.today();
        if (state.claimedOn(today)) {
            return icon(Material.CHEST, false, "<yellow>Daily reward: <gray>Claimed",
                    "<gray>Next in <white>" + RewardsModule.duration(s.untilTomorrow()),
                    "<gray>Tomorrow: <white>" + s.dailyFor(state.streak + 1).describe(economy),
                    "",
                    "<dark_gray>Days start at 00:00 UTC");
        }
        int day = state.nextStreakDay(today);
        return icon(Material.CHEST, true, "<yellow>Daily reward: <green>Ready",
                "<gray>Day <white>" + day + "</white> of your streak",
                "<gray>Reward: <white>" + s.dailyFor(day).describe(economy),
                "",
                "<yellow>Click to claim");
    }

    private ItemProvider streak() {
        RewardSettings s = module.settings();
        if (s.daily().isEmpty()) {
            return ItemProvider.EMPTY;
        }
        RewardState state = state();
        LocalDate today = s.today();
        int current = state.liveStreak(today);
        int position = state.claimedOn(today) ? state.streak : state.nextStreakDay(today);
        int highlight = (Math.max(1, position) - 1) % s.daily().size();
        List<String> lore = new ArrayList<>();
        for (int i = 0; i < s.daily().size(); i++) {
            lore.add((i == highlight ? "<green>> " : "<dark_gray>  ") + "Day " + (i + 1) + ": " + s.daily().get(i).describe(economy));
        }
        lore.add("");
        lore.add("<gray>Best: <white>" + state.best + " " + days(state.best));
        lore.add("<gray>Miss a day (UTC) and it starts over.");
        return icon(Material.BLAZE_POWDER, false, "<gold>Login streak: <white>" + current + " " + days(current),
                lore.toArray(String[]::new));
    }

    private ItemProvider goal() {
        RewardState state = state();
        Goal goal = module.activeGoal(state);
        if (goal == null) {
            return ItemProvider.EMPTY;
        }
        return icon(Material.BOOK, true,
                "<yellow>Starter goal " + module.goalNumber(goal) + " of " + module.settings().goals().size(),
                "<gray>" + goal.text(),
                "<gray>Reward: <white>" + goal.reward().describe(economy));
    }

    private ItemProvider bonus() {
        RewardSettings s = module.settings();
        RewardState state = state();
        int played = RewardsModule.playedMinutes(player);
        boolean open = s.saleMilestones().stream().anyMatch(m -> !state.claimed.contains(m.key()));
        if (!open || played >= s.bonusWindowMinutes()) {
            return ItemProvider.EMPTY;
        }
        List<String> lore = new ArrayList<>();
        lore.add("<gray>Extra money the first times you /sell.");
        lore.add("<gray>Sold so far: <gold>" + economy.format(state.sold));
        lore.add("");
        for (SaleMilestone milestone : s.saleMilestones()) {
            boolean done = state.claimed.contains(milestone.key());
            lore.add((done ? "<green>Done: " : "<white>") + "earn " + economy.format(milestone.earned())
                    + " <gray>for <gold>+" + economy.format(milestone.bonus()));
        }
        lore.add("");
        lore.add("<gray>Ends in <white>" + RewardsModule.minutes(s.bonusWindowMinutes() - played) + "</white> of play");
        return icon(Material.GOLD_NUGGET, true, "<gold>New player bonus", lore.toArray(String[]::new));
    }

    private ItemProvider milestone(Milestone milestone) {
        RewardState state = state();
        String time = RewardsModule.minutes(milestone.minutes());
        String reward = "<gray>Reward: <white>" + milestone.reward().describe(economy);
        if (state.claimed.contains(milestone.key())) {
            return icon(Material.CLOCK, true, "<yellow>" + time + " played: <green>Claimed", reward);
        }
        int left = milestone.minutes() - RewardsModule.playedMinutes(player);
        if (left <= 0) {
            return icon(Material.CLOCK, false, "<yellow>" + time + " played: <green>Reached", reward, "", "<yellow>Click to collect");
        }
        return icon(Material.CLOCK, false, "<yellow>" + time + " played", reward,
                "<gray><white>" + RewardsModule.minutes(left) + "</white> to go");
    }

    private static String days(int count) {
        return count == 1 ? "day" : "days";
    }

    private static ItemProvider icon(Material material, boolean glint, String name, String... lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(line(name));
        List<Component> lines = new ArrayList<>(lore.length);
        for (String text : lore) {
            lines.add(line(text.isEmpty() ? "<dark_gray>" : text));
        }
        meta.lore(lines);
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        if (glint) {
            meta.setEnchantmentGlintOverride(true);
        }
        stack.setItemMeta(meta);
        return new ItemWrapper(stack);
    }

    private static Component line(String miniMessage) {
        return MINI.deserialize(miniMessage).decoration(TextDecoration.ITALIC, false);
    }
}
