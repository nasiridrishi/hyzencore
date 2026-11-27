package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Schedulers;
import net.kyori.adventure.text.Component;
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
import java.util.function.Consumer;

/** The viewer's active listings. Clicking one pulls it, and the item goes to the mailbox. */
final class MyListingsMenu {

    private static final String CONTENT_ROW = "x x x x x x x x x";
    private static final String NAV_ROW = "< # H # C # I # >";
    private static final int LIMIT = 500;

    private final HyzenCore plugin;
    private final AuctionModule module;
    private final Player player;

    private final List<Listing> loaded = new ArrayList<>();
    private PagedGui<Item> gui;
    private Item info;

    MyListingsMenu(HyzenCore plugin, AuctionModule module, Player player) {
        this.plugin = plugin;
        this.module = module;
        this.player = player;
    }

    void open() {
        fetch(listings -> Window.builder()
                .setUpperGui(gui(listings))
                .setTitle(AuctionMenu.line("<dark_gray>Your listings"))
                .setViewer(player)
                .build()
                .open());
    }

    private void fetch(Consumer<List<Listing>> then) {
        module.repository().bySeller(player.getUniqueId(), LIMIT)
                .thenAccept(listings -> Schedulers.entity(plugin, player, () -> {
                    loaded.clear();
                    loaded.addAll(listings);
                    then.accept(listings);
                }, () -> { }))
                .exceptionally(error -> {
                    plugin.messages().send(player, "ah-unavailable");
                    plugin.getLogger().warning("Auction my-listings failed: " + error.getMessage());
                    return null;
                });
    }

    private PagedGui<Item> gui(List<Listing> listings) {
        gui = PagedGui.ofItems(structure(), icons(listings));
        return gui;
    }

    private void refresh() {
        if (gui != null) {
            fetch(listings -> {
                gui.setContent(icons(listings));
                info.notifyWindows();
            });
        }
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
                .addIngredient('H', historyButton())
                .addIngredient('C', backButton())
                .addIngredient('I', infoButton());
    }

    private List<Item> icons(List<Listing> listings) {
        List<Item> out = new ArrayList<>(listings.size());
        for (Listing listing : listings) {
            out.add(icon(listing));
        }
        return out;
    }

    private Item icon(Listing listing) {
        ItemStack stack = listing.item().clone();
        ItemMeta meta = stack.getItemMeta();
        List<Component> lore = meta.lore() == null ? new ArrayList<>() : new ArrayList<>(meta.lore());
        lore.add(AuctionMenu.line("<dark_gray>"));
        lore.add(AuctionMenu.line("<gray>Price: <gold>" + module.economy().format(listing.price())));
        lore.add(AuctionMenu.line("<gray>Time left: <yellow>" + AuctionMenu.remaining(listing.expiresAt())));
        lore.add(AuctionMenu.line("<dark_gray>"));
        lore.add(AuctionMenu.line("<red>Click to cancel"));
        lore.add(AuctionMenu.line("<dark_gray>The item goes to your mailbox."));
        meta.lore(lore);
        stack.setItemMeta(meta);

        return Item.builder()
                .setItemProvider(new ItemWrapper(stack))
                .addClickHandler(click -> Schedulers.entity(plugin, player, () -> {
                    module.cancel(player, listing.id());
                    Schedulers.entityLater(plugin, player, this::refresh, () -> { }, 10L);
                }, () -> { }))
                .build();
    }

    private Item infoButton() {
        info = Item.builder()
                .setItemProvider(viewer -> {
                    int cap = module.listingCap(player);
                    String of = cap == Integer.MAX_VALUE ? "" : "<gray> of <white>" + cap;
                    return AuctionMenu.button(Material.PAPER, "<gold>Your listings\n<white>"
                            + loaded.size() + of + "<gray> slots used");
                })
                .build();
        return info;
    }

    private Item historyButton() {
        return Item.builder()
                .setItemProvider(AuctionMenu.button(Material.BOOK,
                        "<yellow>History\n<gray>What you sold, bought, and got back."))
                .addClickHandler(click -> Schedulers.entity(plugin, player,
                        () -> module.openHistory(player), () -> { }))
                .build();
    }

    private Item backButton() {
        return Item.builder()
                .setItemProvider(AuctionMenu.button(Material.BARRIER, "<red>Back"))
                .addClickHandler(click -> Schedulers.entity(plugin, player,
                        () -> new AuctionMenu(plugin, module, player).open(), () -> { }))
                .build();
    }

    private Item pageButton(int step) {
        String name = step > 0 ? "<yellow>Next page" : "<yellow>Previous page";
        return BoundItem.pagedBuilder()
                .setItemProvider((viewer, paged) -> {
                    int target = paged.getPage() + step;
                    return target >= 0 && target < paged.getPageCount()
                            ? AuctionMenu.button(Material.ARROW, name) : ItemProvider.EMPTY;
                })
                .addClickHandler((item, paged, click) -> {
                    int target = paged.getPage() + step;
                    if (target >= 0 && target < paged.getPageCount()) {
                        paged.setPage(target);
                    }
                })
                .build();
    }
}
