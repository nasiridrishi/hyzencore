package com.hyzensmp.core.module.crates;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Material;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import xyz.xenondevs.invui.item.Item;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class Icons {

    private static final MiniMessage MINI = MiniMessage.miniMessage();

    private Icons() {
    }

    static ItemStack icon(Material material, String title, List<String> lore, boolean glint) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(line(title));
        List<Component> lines = new ArrayList<>(lore.size());
        for (String text : lore) {
            lines.add(line(text));
        }
        meta.lore(lines);
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        if (glint) {
            meta.setEnchantmentGlintOverride(true);
        }
        stack.setItemMeta(meta);
        return stack;
    }

    static ItemStack icon(Material material, String title, List<String> lore) {
        return icon(material, title, lore, false);
    }

    static Item filler() {
        return Item.simple(icon(Material.GRAY_STAINED_GLASS_PANE, " ", List.of()));
    }

    static ItemStack cosmetic(Catalogue.Cosmetic cosmetic, List<String> lore, boolean glint) {
        return icon(cosmetic.icon(), cosmetic.title(), lore, glint);
    }

    static String kind(Catalogue.Cosmetic cosmetic) {
        return cosmetic.kind() == Catalogue.Kind.TAG ? "Chat tag" : "Trail";
    }

    static String preview(Catalogue.Cosmetic cosmetic, String playerName) {
        return cosmetic.kind() == Catalogue.Kind.TAG
                ? "<gray>Shows as: " + MINI.serialize(cosmetic.tag()) + " <white>" + MINI.escapeTags(playerName)
                : "<gray>Particles behind you as you walk";
    }

    static String percent(double chance) {
        return String.format(Locale.ROOT, chance < 1 ? "%.2f%%" : "%.1f%%", chance);
    }

    static Component line(String miniMessage) {
        return MINI.deserialize(miniMessage).decoration(TextDecoration.ITALIC, false);
    }
}
