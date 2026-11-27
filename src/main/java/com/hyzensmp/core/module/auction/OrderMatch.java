package com.hyzensmp.core.module.auction;

import org.bukkit.Material;
import org.bukkit.block.Container;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.OminousBottleMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.inventory.meta.SuspiciousStewMeta;
import org.bukkit.potion.PotionEffect;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** What a buy order asks for: material, enchantments and potion effect. Name, lore and the rest never count. */
final class OrderMatch {

    /** Every real one carries an effect or enchantment, so ordered by bare name it could never fill. */
    static final Set<Material> NEED_HAND = EnumSet.of(Material.POTION, Material.SPLASH_POTION,
            Material.LINGERING_POTION, Material.TIPPED_ARROW, Material.ENCHANTED_BOOK, Material.SUSPICIOUS_STEW);

    private OrderMatch() {
    }

    /** One of {@code source}, stripped to the parts an order matches on. */
    static ItemStack template(ItemStack source) {
        ItemStack out = new ItemStack(source.getType());
        if (!source.hasItemMeta()) {
            return out;
        }
        ItemMeta from = source.getItemMeta();
        ItemMeta to = out.getItemMeta();
        if (to == null) {
            return out;
        }
        from.getEnchants().forEach((enchantment, level) -> to.addEnchant(enchantment, level, true));
        if (from instanceof EnchantmentStorageMeta stored && to instanceof EnchantmentStorageMeta into) {
            stored.getStoredEnchants().forEach((enchantment, level) -> into.addStoredEnchant(enchantment, level, true));
        }
        if (from instanceof PotionMeta potion && to instanceof PotionMeta into) {
            if (potion.getBasePotionType() != null) {
                into.setBasePotionType(potion.getBasePotionType());
            }
            for (PotionEffect effect : potion.getCustomEffects()) {
                into.addCustomEffect(effect, true);
            }
        }
        if (from instanceof SuspiciousStewMeta stew && to instanceof SuspiciousStewMeta into) {
            for (PotionEffect effect : stew.getCustomEffects()) {
                into.addCustomEffect(effect, true);
            }
        }
        if (from instanceof OminousBottleMeta bottle && to instanceof OminousBottleMeta into
                && bottle.hasAmplifier() && bottle.getAmplifier() > 0) {
            into.setAmplifier(bottle.getAmplifier());
        }
        out.setItemMeta(to);
        return out;
    }

    /** Equal keys fill the same order. Sorted, so the order enchantments were applied in never matters. */
    static String key(ItemStack stack) {
        StringBuilder key = new StringBuilder(stack.getType().getKey().toString());
        if (!stack.hasItemMeta()) {
            return key.toString();
        }
        ItemMeta meta = stack.getItemMeta();
        TreeSet<String> parts = new TreeSet<>();
        enchants(parts, "e:", meta.getEnchants());
        if (meta instanceof EnchantmentStorageMeta stored) {
            enchants(parts, "s:", stored.getStoredEnchants());
        }
        if (meta instanceof PotionMeta potion) {
            if (potion.getBasePotionType() != null) {
                parts.add("p:" + potion.getBasePotionType().getKey().asString());
            }
            effects(parts, potion.getCustomEffects());
        }
        if (meta instanceof SuspiciousStewMeta stew) {
            effects(parts, stew.getCustomEffects());
        }
        // Level I may or may not be written out, so only a higher level is part of the key.
        if (meta instanceof OminousBottleMeta bottle && bottle.hasAmplifier() && bottle.getAmplifier() > 0) {
            parts.add("o:" + bottle.getAmplifier());
        }
        for (String part : parts) {
            key.append('|').append(part);
        }
        return key.toString();
    }

    /** A worn tool or a full shulker matches on material alone, so neither may fill an order. */
    static boolean deliverable(ItemStack stack, AuctionSettings settings) {
        if (stack == null || stack.getType().isAir() || stack.getAmount() <= 0) {
            return false;
        }
        if (stack.hasItemMeta()) {
            ItemMeta meta = stack.getItemMeta();
            if (meta instanceof Damageable worn && worn.hasDamage()) {
                return false;
            }
            if (meta instanceof BlockStateMeta block && block.hasBlockState()
                    && block.getBlockState() instanceof Container container
                    && !container.getInventory().isEmpty()) {
                return false;
            }
            if (meta instanceof BundleMeta bundle && bundle.hasItems()) {
                return false;
            }
        }
        return ItemGuard.check(stack, settings.blockedItems(), settings.blockedNames()) == null;
    }

    private static void effects(TreeSet<String> parts, List<PotionEffect> effects) {
        for (PotionEffect effect : effects) {
            parts.add("c:" + effect.getType().getKey().asString() + ":" + effect.getAmplifier()
                    + ":" + effect.getDuration());
        }
    }

    private static void enchants(TreeSet<String> parts, String prefix, Map<Enchantment, Integer> enchants) {
        enchants.forEach((enchantment, level) -> parts.add(prefix + enchantment.getKey().asString() + ":" + level));
    }
}
