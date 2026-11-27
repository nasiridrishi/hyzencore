package com.hyzensmp.core.module.rewards;

import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.module.shop.ShopModule;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.inventory.CookingRecipe;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Recipe;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.ShapelessRecipe;
import org.bukkit.inventory.StonecuttingRecipe;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Logger;

record RewardSettings(int checkSeconds, double clockOffsetHours, boolean remindOnJoin, Reward starterKit,
                      List<Goal> goals, int bonusWindowMinutes, List<SaleMilestone> saleMilestones,
                      List<Reward> daily, List<Milestone> playtime) {

    enum GoalType { SETHOME, SELL, DAILY }

    record Goal(GoalType type, String text, Reward reward) {
        String key() {
            return "goal:" + type.name().toLowerCase(Locale.ROOT);
        }
    }

    record SaleMilestone(BigDecimal earned, BigDecimal bonus) {
        String key() {
            return "sales:" + earned.toPlainString();
        }
    }

    record Milestone(int minutes, Reward reward) {
        String key() {
            return "playtime:" + minutes;
        }
    }

    private static final String ROOT = "modules.rewards.";

    LocalDate today() {
        return LocalDate.ofInstant(now(), ZoneOffset.UTC);
    }

    Duration untilTomorrow() {
        Instant midnight = today().plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        return Duration.between(now(), midnight);
    }

    private Instant now() {
        return Instant.now().plusSeconds(Math.round(clockOffsetHours * 3600));
    }

    Reward dailyFor(int streakDay) {
        return daily.get((Math.max(1, streakDay) - 1) % daily.size());
    }

    static RewardSettings load(FileConfiguration config, ShopModule shop, Logger log) {
        Parser parser = new Parser(shop, log);
        List<Goal> goals = new ArrayList<>();
        ConfigurationSection goalSection = config.getConfigurationSection(ROOT + "goals");
        if (goalSection != null) {
            for (String id : goalSection.getKeys(false)) {
                GoalType type = parser.goalType(id);
                ConfigurationSection goal = goalSection.getConfigurationSection(id);
                if (type == null || goal == null || goals.stream().anyMatch(g -> g.type() == type)) {
                    log.warning("Rewards: goal '" + id + "' is not one of sethome, sell, daily, or is listed twice; skipping.");
                    continue;
                }
                goals.add(new Goal(type, goal.getString("text", id), parser.items(goal.getConfigurationSection("items"), "goal " + id)));
            }
        }

        List<SaleMilestone> sales = new ArrayList<>();
        ConfigurationSection saleSection = config.getConfigurationSection(ROOT + "new-player-bonus.milestones");
        if (saleSection != null) {
            for (String earned : saleSection.getKeys(false)) {
                BigDecimal threshold = parser.number(earned);
                BigDecimal bonus = parser.money(saleSection.getDouble(earned));
                if (threshold == null || threshold.signum() <= 0 || bonus.signum() <= 0) {
                    log.warning("Rewards: new-player bonus milestone '" + earned + "' needs a positive amount and bonus; skipping.");
                    continue;
                }
                sales.add(new SaleMilestone(threshold, bonus));
            }
            sales.sort(Comparator.comparing(SaleMilestone::earned));
        }

        List<Reward> daily = new ArrayList<>();
        ConfigurationSection dailySection = config.getConfigurationSection(ROOT + "daily");
        if (dailySection != null) {
            List<String> days = new ArrayList<>(dailySection.getKeys(false));
            days.removeIf(day -> parser.whole(day) == null);
            days.sort(Comparator.comparing(parser::whole));
            for (String day : days) {
                daily.add(parser.reward(dailySection.getConfigurationSection(day), "daily day " + day));
            }
        }

        List<Milestone> playtime = new ArrayList<>();
        ConfigurationSection playSection = config.getConfigurationSection(ROOT + "playtime");
        if (playSection != null) {
            for (String minutes : playSection.getKeys(false)) {
                Integer at = parser.whole(minutes);
                if (at == null || at <= 0) {
                    log.warning("Rewards: playtime milestone '" + minutes + "' is not a number of minutes; skipping.");
                    continue;
                }
                playtime.add(new Milestone(at, parser.reward(playSection.getConfigurationSection(minutes), "playtime " + minutes)));
            }
            playtime.sort(Comparator.comparingInt(Milestone::minutes));
        }

        return new RewardSettings(
                Math.max(5, config.getInt(ROOT + "check-seconds", 60)),
                config.getDouble(ROOT + "clock-offset-hours", 0),
                config.getBoolean(ROOT + "remind-on-join", true),
                parser.items(config.getConfigurationSection(ROOT + "starter-kit"), "starter kit"),
                List.copyOf(goals),
                Math.max(0, config.getInt(ROOT + "new-player-bonus.window-minutes", 120)),
                List.copyOf(sales), List.copyOf(daily), List.copyOf(playtime));
    }

    private record Parser(ShopModule shop, Logger log) {

        Reward reward(ConfigurationSection section, String where) {
            if (section == null) {
                return Reward.NONE;
            }
            BigDecimal money = money(section.getDouble("money", 0));
            if (money.signum() < 0) {
                log.warning("Rewards: " + where + " has a negative money amount; using 0.");
                money = Reward.NONE.money();
            }
            return new Reward(money, items(section.getConfigurationSection("items"), where).items());
        }

        Reward items(ConfigurationSection section, String where) {
            if (section == null) {
                return Reward.NONE;
            }
            Map<Material, Integer> items = new LinkedHashMap<>();
            for (String key : section.getKeys(false)) {
                Material material = Material.matchMaterial(key);
                int amount = section.getInt(key, 0);
                Material into;
                if (material == null || amount <= 0 || amount > 64 * 36) {
                    log.warning("Rewards: '" + key + "' in " + where + " is not an item with an amount of 1-2304; skipping.");
                } else if (!FairPlay.allowed(material)) {
                    log.warning("Rewards: " + where + " offers " + key + ", which breaks the fair-play rule (gear or PvP value); skipping.");
                } else if (shop != null && shop.sellable(material)) {
                    log.warning("Rewards: " + where + " offers " + key + ", which /sell buys, so it would pay out money; skipping.");
                } else if ((into = shop == null ? null : sellsAs(material)) != null) {
                    log.warning("Rewards: " + where + " offers " + key + ", which crafts or smelts into " + into
                            + ", which /sell buys, so it would pay out money; skipping.");
                } else {
                    items.merge(material, amount, Integer::sum);
                }
            }
            return new Reward(Reward.NONE.money(), Collections.unmodifiableMap(items));
        }

        /** One step from a sale: a recipe made of this item alone (9 iron ingots from a block) whose result /sell buys. */
        Material sellsAs(Material material) {
            ItemStack probe = new ItemStack(material);
            Iterator<Recipe> recipes = Bukkit.recipeIterator();
            while (recipes.hasNext()) {
                Recipe recipe = recipes.next();
                Material result = recipe.getResult().getType();
                if (result == material || !shop.sellable(result)) {
                    continue;
                }
                List<RecipeChoice> inputs = switch (recipe) {
                    case ShapedRecipe shaped -> shaped.getChoiceMap().values().stream().filter(Objects::nonNull).toList();
                    case ShapelessRecipe shapeless -> shapeless.getChoiceList();
                    case CookingRecipe<?> cooking -> List.of(cooking.getInputChoice());
                    case StonecuttingRecipe cutting -> List.of(cutting.getInputChoice());
                    default -> List.of();
                };
                if (!inputs.isEmpty() && inputs.stream().allMatch(choice -> choice.test(probe))) {
                    return result;
                }
            }
            return null;
        }

        GoalType goalType(String id) {
            try {
                return GoalType.valueOf(id.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException unknown) {
                return null;
            }
        }

        BigDecimal money(double value) {
            return BigDecimal.valueOf(value).setScale(EconomyService.SCALE, RoundingMode.HALF_UP);
        }

        BigDecimal number(String raw) {
            try {
                return new BigDecimal(raw).setScale(EconomyService.SCALE, RoundingMode.HALF_UP);
            } catch (NumberFormatException bad) {
                return null;
            }
        }

        Integer whole(String raw) {
            try {
                return Integer.parseInt(raw.trim());
            } catch (NumberFormatException bad) {
                return null;
            }
        }
    }
}
