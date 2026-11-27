package com.hyzensmp.core.module.coins;

import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import java.util.logging.Logger;

/** Everything under {@code modules.coins}, re-read after {@code /hyzencore reload}. */
record CoinSettings(String symbol, Map<Tier, Double> secondsPerCoin, int windowSeconds,
                    int saveSeconds, boolean onePerIp, boolean earnWhileVanished, boolean notifyEarn,
                    int movingMinBlocks, int movingMinLooks, boolean movingRequireInput, int blocksMinPositions,
                    int fightingMinHits, int fightingMinPositions, int clickSamples, double clickSameRatio,
                    int clickPenaltySeconds, String shopTitle, List<ShopEntry> shop) {

    /** Highest wins. NONE earns nothing: vanished, or a second account on one connection. */
    enum Tier { NONE, AFK, MOVING, BLOCKS, FIGHTING }

    /** One /hcshop entry. {@code limit} is per player and {@code stock} server-wide, both per window; 0 = none. */
    record ShopEntry(String key, Material material, int amount, long price, String name,
                     Map<Enchantment, Integer> enchantments, int limit, int stock, int windowHours) {

        ItemStack stack() {
            ItemStack stack = new ItemStack(material, amount);
            if (enchantments.isEmpty()) {
                return stack;
            }
            ItemMeta meta = stack.getItemMeta();
            enchantments.forEach((enchantment, level) -> {
                if (meta instanceof EnchantmentStorageMeta book) {
                    book.addStoredEnchant(enchantment, level, true);
                } else {
                    meta.addEnchant(enchantment, level, true);
                }
            });
            stack.setItemMeta(meta);
            return stack;
        }

        /** Slots one purchase needs, counting every full stack. */
        int stacks() {
            int max = material.getMaxStackSize();
            return (amount + max - 1) / max;
        }
    }

    private static final String ROOT = "modules.coins.";
    private static final int MAX_AMOUNT = 64 * 36;

    double seconds(Tier tier) {
        return secondsPerCoin.getOrDefault(tier, 0.0);
    }

    ShopEntry entry(String key) {
        for (ShopEntry entry : shop) {
            if (entry.key().equals(key)) {
                return entry;
            }
        }
        return null;
    }

    static CoinSettings load(FileConfiguration config, Logger log, Predicate<Material> sellable) {
        Map<Tier, Double> seconds = new EnumMap<>(Tier.class);
        seconds.put(Tier.AFK, minutes(config, "afk", 10, log));
        seconds.put(Tier.MOVING, minutes(config, "moving", 8, log));
        seconds.put(Tier.BLOCKS, minutes(config, "blocks", 6, log));
        seconds.put(Tier.FIGHTING, minutes(config, "fighting", 5, log));

        return new CoinSettings(
                config.getString(ROOT + "symbol", "HC"),
                Map.copyOf(seconds),
                Math.max(5, config.getInt(ROOT + "activity-window-seconds", 60)),
                Math.max(5, config.getInt(ROOT + "save-seconds", 60)),
                config.getBoolean(ROOT + "one-account-per-ip", true),
                config.getBoolean(ROOT + "earn-while-vanished", false),
                config.getBoolean(ROOT + "notify-earn", true),
                Math.max(1, config.getInt(ROOT + "moving.min-blocks", 12)),
                Math.max(0, config.getInt(ROOT + "moving.min-look-changes", 3)),
                config.getBoolean(ROOT + "moving.require-input", true),
                Math.max(1, config.getInt(ROOT + "blocks.min-positions", 6)),
                Math.max(1, config.getInt(ROOT + "fighting.min-hits", 3)),
                Math.max(1, config.getInt(ROOT + "fighting.min-positions", 3)),
                Math.max(4, config.getInt(ROOT + "autoclicker.samples", 12)),
                Math.clamp(config.getDouble(ROOT + "autoclicker.max-same-ratio", 0.8), 0.3, 1.0),
                Math.max(0, config.getInt(ROOT + "autoclicker.penalty-seconds", 300)),
                config.getString(ROOT + "shop.title", "<dark_gray>Hyzen Coin Shop"),
                shop(config.getConfigurationSection(ROOT + "shop.items"), log, sellable));
    }

    private static double minutes(FileConfiguration config, String tier, double fallback, Logger log) {
        double minutes = config.getDouble(ROOT + "minutes-per-coin." + tier, fallback);
        if (minutes <= 0) {
            log.warning("Coins: minutes-per-coin." + tier + " must be above 0; using " + fallback + ".");
            minutes = fallback;
        }
        return Math.max(1.0, minutes * 60);
    }

    private static List<ShopEntry> shop(ConfigurationSection section, Logger log, Predicate<Material> sellable) {
        List<ShopEntry> out = new ArrayList<>();
        if (section == null) {
            log.warning("Coins: no modules.coins.shop.items configured; /hcshop is empty.");
            return out;
        }
        for (String key : section.getKeys(false)) {
            ConfigurationSection entry = section.getConfigurationSection(key);
            if (entry == null) {
                continue;
            }
            Material material = Material.matchMaterial(entry.getString("material", key));
            if (material == null || !material.isItem() || material.isAir()) {
                log.warning("Coins: shop item '" + key + "' has no valid material; skipping.");
                continue;
            }
            long price = entry.getLong("price", 0);
            if (price <= 0) {
                log.warning("Coins: shop item '" + key + "' needs a price above 0; skipping.");
                continue;
            }
            int amount = entry.getInt("amount", 1);
            if (amount < 1 || amount > MAX_AMOUNT) {
                log.warning("Coins: shop item '" + key + "' amount must be 1-" + MAX_AMOUNT + "; skipping.");
                continue;
            }
            Map<Enchantment, Integer> enchantments = enchantments(key, entry.getConfigurationSection("enchantments"), log);
            if (enchantments == null) {
                continue;
            }
            if (sellable.test(material)) {
                log.warning("Coins: shop item '" + key + "' (" + material + ") also sells to /sell, so coins spent on it turn into money.");
            }
            out.add(new ShopEntry(key.toLowerCase(Locale.ROOT), material, amount, price, entry.getString("name"),
                    enchantments, Math.max(0, entry.getInt("limit", 0)), Math.max(0, entry.getInt("stock", 0)),
                    Math.max(0, entry.getInt("window-hours", 0))));
        }
        return List.copyOf(out);
    }

    /** Null when an entry names an unknown enchantment, so a typo skips the item rather than selling a plain one. */
    private static Map<Enchantment, Integer> enchantments(String key, ConfigurationSection section, Logger log) {
        Map<Enchantment, Integer> out = new LinkedHashMap<>();
        if (section == null) {
            return out;
        }
        var registry = RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT);
        for (String name : section.getKeys(false)) {
            NamespacedKey id = NamespacedKey.fromString(name.toLowerCase(Locale.ROOT));
            Enchantment enchantment = id == null ? null : registry.get(id);
            int level = section.getInt(name, 1);
            if (enchantment == null || level < 1) {
                log.warning("Coins: shop item '" + key + "' has an unknown enchantment or level '" + name + "'; skipping.");
                return null;
            }
            out.put(enchantment, level);
        }
        return out;
    }
}
