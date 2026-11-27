package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.auction.AuctionRepository.Filter;
import com.hyzensmp.core.module.auction.AuctionRepository.TypeCount;
import com.hyzensmp.core.util.Schedulers;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import xyz.xenondevs.invui.gui.Markers;
import xyz.xenondevs.invui.gui.PagedGui;
import xyz.xenondevs.invui.gui.Structure;
import xyz.xenondevs.invui.item.BoundItem;
import xyz.xenondevs.invui.item.Item;
import xyz.xenondevs.invui.item.ItemProvider;
import xyz.xenondevs.invui.item.ItemWrapper;
import xyz.xenondevs.invui.window.Window;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Type picker for the browse filter. Built from what is actually listed right now, so it can never
 * offer a type with nothing behind it. One query, no paging state: the whole list fits in one fetch.
 */
final class TypeFilterMenu {

    private static final MiniMessage MINI = MiniMessage.miniMessage();
    private static final String CONTENT_ROW = "x x x x x x x x x";
    private static final String NAV_ROW = "< # # X C # # # >";

    private final HyzenCore plugin;
    private final AuctionModule module;
    private final Player player;
    private final AuctionMenu parent;

    TypeFilterMenu(HyzenCore plugin, AuctionModule module, Player player, AuctionMenu parent) {
        this.plugin = plugin;
        this.module = module;
        this.player = player;
        this.parent = parent;
    }

    void open() {
        AuctionSettings settings = module.settings();
        int capacity = settings.slotsPerPage() * settings.pageBuffer();
        module.repository().distinctTypes(capacity)
                .thenAccept(types -> Schedulers.entity(plugin, player,
                        () -> show(types, "<dark_gray>Filter by type"), () -> { }))
                .exceptionally(error -> {
                    plugin.messages().send(player, "ah-unavailable");
                    plugin.getLogger().warning("Auction type filter failed: " + error.getMessage());
                    return null;
                });
    }

    /** Show a set the caller already has, e.g. search results. Must be on the viewer's thread. */
    void open(List<TypeCount> types, String title) {
        show(types, title, null, 0);
    }

    /** Search results where custom names matched too: {@code named} comes first, then the types. */
    void open(List<TypeCount> types, String title, Filter named, int namedCount) {
        show(types, title, named, namedCount);
    }

    private void show(List<TypeCount> types, String title) {
        show(types, title, null, 0);
    }

    private void show(List<TypeCount> types, String title, Filter named, int namedCount) {
        Window.builder()
                .setUpperGui(gui(types, named, namedCount))
                .setTitle(line(title))
                .setViewer(player)
                .build()
                .open();
    }

    PagedGui<Item> gui(List<TypeCount> types) {
        return gui(types, null, 0);
    }

    PagedGui<Item> gui(List<TypeCount> types, Filter named, int namedCount) {
        List<Item> icons = new ArrayList<>(types.size() + 1);
        if (named != null) {
            icons.add(namedIcon(named, namedCount));
        }
        for (TypeCount type : types) {
            icons.add(icon(type));
        }
        return PagedGui.ofItems(structure(), icons);
    }

    private Structure structure() {
        int rows = module.settings().menuRows();
        String[] pattern = new String[rows];
        Arrays.fill(pattern, 0, rows - 1, CONTENT_ROW);
        pattern[rows - 1] = NAV_ROW;

        return new Structure(pattern)
                .addIngredient('x', Markers.CONTENT_LIST_SLOT_HORIZONTAL)
                .addIngredient('#', Item.EMPTY)
                .addIngredient('<', pageButton(-1))
                .addIngredient('>', pageButton(1))
                .addIngredient('X', clearButton())
                .addIngredient('C', backButton());
    }

    private Item icon(TypeCount type) {
        // An item type can outlive the material, e.g. after a Minecraft update renames one.
        Material material = Material.matchMaterial(type.itemType());
        ItemStack stack = new ItemStack(material == null ? Material.PAPER : material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(line("<yellow>" + AuctionMenu.pretty(type.itemType())));
        meta.lore(List.of(line("<gray>Listed: <white>" + type.count()),
                line("<dark_gray>Click to filter")));
        stack.setItemMeta(meta);
        return Item.builder()
                .setItemProvider(new ItemWrapper(stack))
                .addClickHandler(click -> reopen(type.itemType()))
                .build();
    }

    private Item namedIcon(Filter named, int count) {
        ItemStack stack = new ItemStack(Material.NAME_TAG);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(line("<yellow>Items " + AuctionMenu.describe(named)));
        meta.lore(List.of(line("<gray>Listed: <white>" + (count >= SearchPrompt.NAMED_CAP ? count + "+" : count)),
                line("<dark_gray>Renamed items only"), line("<dark_gray>Click to show")));
        stack.setItemMeta(meta);
        return Item.builder()
                .setItemProvider(new ItemWrapper(stack))
                .addClickHandler(click -> Schedulers.entity(plugin, player, () -> parent.openFiltered(named), () -> { }))
                .build();
    }

    private Item clearButton() {
        return Item.builder()
                .setItemProvider(button(Material.BUCKET, "<yellow>Show everything"))
                .addClickHandler(click -> reopen(null))
                .build();
    }

    /** Back keeps whatever filter the browse menu already had. */
    private Item backButton() {
        return Item.builder()
                .setItemProvider(button(Material.BARRIER, "<red>Back"))
                .addClickHandler(click -> Schedulers.entity(plugin, player,
                        () -> parent.openFiltered(parent.filter()), () -> { }))
                .build();
    }

    private void reopen(String type) {
        // InvUI refuses a second open while one is being handled; hand it to the viewer's thread.
        Schedulers.entity(plugin, player, () -> parent.openFiltered(type), () -> { });
    }

    private Item pageButton(int step) {
        String name = step > 0 ? "<yellow>Next page" : "<yellow>Previous page";
        return BoundItem.pagedBuilder()
                .setItemProvider((viewer, gui) -> {
                    int target = gui.getPage() + step;
                    return target >= 0 && target < gui.getPageCount()
                            ? button(Material.ARROW, name) : ItemProvider.EMPTY;
                })
                .addClickHandler((item, gui, click) -> {
                    int target = gui.getPage() + step;
                    if (target >= 0 && target < gui.getPageCount()) {
                        gui.setPage(target);
                    }
                })
                .build();
    }

    private static ItemProvider button(Material material, String name) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(line(name));
        stack.setItemMeta(meta);
        return new ItemWrapper(stack);
    }

    private static Component line(String miniMessage) {
        return MINI.deserialize(miniMessage).decoration(TextDecoration.ITALIC, false);
    }
}
