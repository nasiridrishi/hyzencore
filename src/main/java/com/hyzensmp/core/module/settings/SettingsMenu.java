package com.hyzensmp.core.module.settings;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.scoreboard.ScoreboardModule;
import com.hyzensmp.core.module.scoreboard.ScoreboardPosition;
import com.hyzensmp.core.settings.Setting;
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

import java.util.ArrayList;
import java.util.List;

/** {@code /settings}: one switch per preference, flipped by clicking it. */
final class SettingsMenu {

    private static final MiniMessage MINI = MiniMessage.miniMessage();

    private record Toggle(Setting setting, Material icon, String name, String what) { }

    private static final List<Toggle> TOGGLES = List.of(
            new Toggle(Setting.TPA, Material.ENDER_PEARL, "Teleport requests", "Others can /tpa to you."),
            new Toggle(Setting.TPAHERE, Material.ENDER_EYE, "Summon requests", "Others can /tpahere you to them."),
            new Toggle(Setting.PUBLIC_CHAT, Material.OAK_SIGN, "Public chat", "See what other players say in chat."),
            new Toggle(Setting.PAYMENTS, Material.GOLD_INGOT, "Payments", "Others can /pay you."),
            new Toggle(Setting.MESSAGES, Material.PAPER, "Private messages", "Others can /msg you."),
            new Toggle(Setting.AH_FASTBUY, Material.CLOCK, "Fast buy", "Auction purchases skip the confirm window."));

    private final HyzenCore plugin;
    private final Player player;

    SettingsMenu(HyzenCore plugin, Player player) {
        this.plugin = plugin;
        this.player = player;
    }

    void open() {
        boolean scoreboard = plugin.modules().get("scoreboard") instanceof ScoreboardModule;
        Structure structure = new Structure("# # # # # # # # #", "# 1 2 3 # 4 5 6 #",
                scoreboard ? "# # # # S # # # #" : "# # # # # # # # #")
                .addIngredient('#', Item.EMPTY);
        for (int i = 0; i < TOGGLES.size(); i++) {
            structure.addIngredient((char) ('1' + i), switchItem(TOGGLES.get(i)));
        }
        if (scoreboard) {
            structure.addIngredient('S', scoreboardItem());
        }
        Window.builder()
                .setUpperGui(Gui.of(structure))
                .setTitle(line("<dark_gray>Your settings"))
                .setViewer(player)
                .build()
                .open();
    }

    private Item switchItem(Toggle toggle) {
        Item[] self = new Item[1];
        self[0] = Item.builder()
                .setItemProvider(viewer -> render(toggle))
                .addClickHandler(click -> {
                    plugin.settings().toggle(player, toggle.setting());
                    self[0].notifyWindows();
                })
                .build();
        return self[0];
    }

    private Item scoreboardItem() {
        Item[] self = new Item[1];
        self[0] = Item.builder()
                .setItemProvider(viewer -> renderScoreboard())
                .addClickHandler(click -> {
                    ScoreboardPosition next = position().next();
                    plugin.settings().set(player, Setting.SCOREBOARD, next.name());
                    if (plugin.modules().get("scoreboard") instanceof ScoreboardModule module) {
                        module.refresh(player);
                    }
                    self[0].notifyWindows();
                })
                .build();
        return self[0];
    }

    private ScoreboardPosition position() {
        return ScoreboardPosition.of(plugin.settings().get(player.getUniqueId(), Setting.SCOREBOARD));
    }

    private ItemProvider renderScoreboard() {
        ScoreboardPosition current = position();
        ItemStack stack = new ItemStack(Material.ITEM_FRAME);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(line("<yellow>Scoreboard: <white>" + current.label()));
        List<Component> lore = new ArrayList<>();
        lore.add(line("<gray>Where your balance shows on screen."));
        lore.add(line("<dark_gray>"));
        for (ScoreboardPosition option : ScoreboardPosition.values()) {
            lore.add(line((option == current ? "<green>> " : "<dark_gray>  ") + option.label()));
        }
        lore.add(line("<dark_gray>"));
        lore.add(line("<gray>Click for the next one"));
        meta.lore(lore);
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        stack.setItemMeta(meta);
        return new ItemWrapper(stack);
    }

    private ItemProvider render(Toggle toggle) {
        boolean on = plugin.settings().enabled(player.getUniqueId(), toggle.setting());
        ItemStack stack = new ItemStack(toggle.icon());
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(line("<yellow>" + toggle.name() + ": " + (on ? "<green>On" : "<red>Off")));
        List<Component> lore = new ArrayList<>();
        lore.add(line("<gray>" + toggle.what()));
        lore.add(line("<dark_gray>"));
        lore.add(line(on ? "<gray>Click to turn off" : "<gray>Click to turn on"));
        meta.lore(lore);
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        if (on) {
            meta.setEnchantmentGlintOverride(true);
        }
        stack.setItemMeta(meta);
        return new ItemWrapper(stack);
    }

    private static Component line(String miniMessage) {
        return MINI.deserialize(miniMessage).decoration(TextDecoration.ITALIC, false);
    }
}
