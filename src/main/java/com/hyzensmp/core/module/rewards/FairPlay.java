package com.hyzensmp.core.module.rewards;

import org.bukkit.Material;

import java.util.Set;

/** The fair-play line for anything the server hands out: no gear, no PvP items, nothing past stone tools. */
final class FairPlay {

    private static final Set<String> FORBIDDEN = Set.of(
            "SHIELD", "BOW", "CROSSBOW", "TRIDENT", "MACE", "ARROW", "SPECTRAL_ARROW", "TIPPED_ARROW",
            "TOTEM_OF_UNDYING", "GOLDEN_APPLE", "ENCHANTED_GOLDEN_APPLE", "ENDER_PEARL", "END_CRYSTAL",
            "EXPERIENCE_BOTTLE", "ENCHANTED_BOOK", "POTION", "SPLASH_POTION", "LINGERING_POTION", "ELYTRA",
            "FIREWORK_ROCKET", "RESPAWN_ANCHOR", "TNT", "TNT_MINECART", "OBSIDIAN", "CRYING_OBSIDIAN",
            "COBWEB", "WIND_CHARGE", "LAVA_BUCKET", "FLINT_AND_STEEL", "FIRE_CHARGE", "CHORUS_FRUIT",
            "DIAMOND", "DIAMOND_BLOCK", "NETHERITE_INGOT", "NETHERITE_SCRAP", "NETHERITE_BLOCK",
            "ANCIENT_DEBRIS", "NETHERITE_UPGRADE_SMITHING_TEMPLATE", "HEAVY_CORE", "BREEZE_ROD");

    private static final Set<String> GEAR_SUFFIXES = Set.of(
            "_HELMET", "_CHESTPLATE", "_LEGGINGS", "_BOOTS", "_ARMOR", "_SPEAR", "_SPAWN_EGG");

    private static final Set<String> TOOL_SUFFIXES = Set.of("_SWORD", "_AXE", "_PICKAXE", "_SHOVEL", "_HOE");

    private FairPlay() {
    }

    static boolean allowed(Material material) {
        if (material == null || !material.isItem() || material.isAir()) {
            return false;
        }
        String name = material.name();
        if (FORBIDDEN.contains(name) || GEAR_SUFFIXES.stream().anyMatch(name::endsWith)) {
            return false;
        }
        if (TOOL_SUFFIXES.stream().anyMatch(name::endsWith)) {
            return !name.endsWith("_SWORD") && (name.startsWith("WOODEN_") || name.startsWith("STONE_"));
        }
        return true;
    }
}
