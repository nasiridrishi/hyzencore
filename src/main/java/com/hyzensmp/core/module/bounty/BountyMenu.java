package com.hyzensmp.core.module.bounty;

import com.hyzensmp.core.HyzenCore;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import xyz.xenondevs.invui.gui.Markers;
import xyz.xenondevs.invui.gui.PagedGui;
import xyz.xenondevs.invui.gui.Structure;
import xyz.xenondevs.invui.item.BoundItem;
import xyz.xenondevs.invui.item.Item;
import xyz.xenondevs.invui.item.ItemProvider;
import xyz.xenondevs.invui.item.ItemWrapper;
import xyz.xenondevs.invui.window.Window;

import java.util.ArrayList;
import java.util.List;

/** Read once when opened, so it does not follow placements made while it is open. */
final class BountyMenu {

    private static final MiniMessage MINI = MiniMessage.miniMessage();
    private static final String CONTENT_ROW = "x x x x x x x x x";
    private static final String NAV_ROW = "< # # # i # # # >";

    private final HyzenCore plugin;
    private final BountyModule module;
    private final Player viewer;
    private final List<BountyRepository.Pot> pots;

    BountyMenu(HyzenCore plugin, BountyModule module, Player viewer, List<BountyRepository.Pot> pots) {
        this.plugin = plugin;
        this.module = module;
        this.viewer = viewer;
        this.pots = pots;
    }

    void open() {
        PagedGui<Item> gui = PagedGui.ofItems(new Structure(CONTENT_ROW, CONTENT_ROW, CONTENT_ROW, CONTENT_ROW, CONTENT_ROW, NAV_ROW)
                .addIngredient('x', Markers.CONTENT_LIST_SLOT_HORIZONTAL)
                .addIngredient('#', Item.EMPTY)
                .addIngredient('<', pageButton(-1))
                .addIngredient('>', pageButton(1))
                .addIngredient('i', Item.simple(info())), heads());
        Window.builder()
                .setUpperGui(gui)
                .setTitle(line(plugin.getConfig().getString("modules.bounty.menu-title", "<dark_gray>Bounties")))
                .setViewer(viewer)
                .build()
                .open();
    }

    private List<Item> heads() {
        List<Item> out = new ArrayList<>(pots.size());
        int rank = 0;
        for (BountyRepository.Pot pot : pots) {
            rank++;
            List<String> lore = new ArrayList<>();
            lore.add("<gold>" + module.economy().format(pot.total()));
            lore.add("<gray>From <white>" + pot.placers() + "</white> player" + (pot.placers() == 1 ? "" : "s"));
            if (pot.target().equals(viewer.getUniqueId())) {
                lore.add("<red>That's you");
            }
            out.add(Item.simple(head(pot, "<yellow>#" + rank + " <white>" + pot.name(), lore)));
        }
        return out;
    }

    private ItemStack info() {
        List<String> lore = new ArrayList<>();
        if (pots.isEmpty()) {
            lore.add("<gray>No bounties right now.");
        }
        lore.add("<gray>Kill a player to take their whole bounty.");
        lore.add("<gray>Place one: <white>/bounty \\<player> \\<amount>");
        lore.add("<gray>Minimum: <gold>" + module.economy().format(module.settings().minAmount()));
        return icon(Material.BOOK, "<yellow>Bounties", lore);
    }

    private Item pageButton(int step) {
        String name = step > 0 ? "<yellow>Next page" : "<yellow>Previous page";
        return BoundItem.pagedBuilder()
                .setItemProvider((viewer, paged) -> {
                    int target = paged.getPage() + step;
                    return target >= 0 && target < paged.getPageCount()
                            ? new ItemWrapper(icon(Material.ARROW, name, List.of())) : ItemProvider.EMPTY;
                })
                .addClickHandler((item, paged, click) -> {
                    int target = paged.getPage() + step;
                    if (target >= 0 && target < paged.getPageCount()) {
                        paged.setPage(target);
                    }
                })
                .build();
    }

    private static ItemStack head(BountyRepository.Pot pot, String title, List<String> lore) {
        ItemStack stack = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta meta = (SkullMeta) stack.getItemMeta();
        meta.setPlayerProfile(Bukkit.createProfile(pot.target(), pot.name()));
        decorate(meta, title, lore);
        stack.setItemMeta(meta);
        return stack;
    }

    private static ItemStack icon(Material material, String title, List<String> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        decorate(meta, title, lore);
        stack.setItemMeta(meta);
        return stack;
    }

    private static void decorate(ItemMeta meta, String title, List<String> lore) {
        meta.displayName(line(title));
        List<Component> lines = new ArrayList<>(lore.size());
        for (String text : lore) {
            lines.add(line(text));
        }
        meta.lore(lines);
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
    }

    private static Component line(String miniMessage) {
        return MINI.deserialize(miniMessage).decoration(TextDecoration.ITALIC, false);
    }
}
