package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.auction.AuctionRepository.Cursor;
import com.hyzensmp.core.module.auction.AuctionRepository.Filter;
import com.hyzensmp.core.module.auction.AuctionRepository.Sort;
import com.hyzensmp.core.settings.Setting;
import com.hyzensmp.core.util.Schedulers;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemFlag;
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

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The {@code /ah} browse grid.
 *
 * <p>One instance per viewer, because InvUI forbids sharing a {@code Gui} or {@code Item} between
 * players, and because the sort, filter and scroll position are per-viewer state.
 *
 * <p>The repository pages by keyset and knows no total count, while {@code PagedGui} derives its page
 * count from the list it holds. The two are reconciled by fetching several GUI pages per query and
 * extending the content list when the viewer reaches the end of what has been loaded.
 */
final class AuctionMenu {

    private static final MiniMessage MINI = MiniMessage.miniMessage();
    private static final String CONTENT_ROW = "x x x x x x x x x";
    private static final String NAV_ROW = "< S F L M Q Y H >";

    private final HyzenCore plugin;
    private final AuctionModule module;
    private final Player player;
    private final AuctionSettings settings;

    private final List<Listing> loaded = new ArrayList<>();
    private Sort sort;
    private Filter filter;
    private Cursor cursor;
    private boolean more = true;
    private boolean loading;

    private PagedGui<Item> gui;
    private Item sortButton;

    AuctionMenu(HyzenCore plugin, AuctionModule module, Player player) {
        this.plugin = plugin;
        this.module = module;
        this.player = player;
        this.settings = module.settings();
        this.sort = savedSort(plugin, player);
    }

    /** AH17: the sort a player last picked comes back next time. */
    private static Sort savedSort(HyzenCore plugin, Player player) {
        try {
            return player == null ? Sort.PRICE_ASC : Sort.valueOf(plugin.settings().get(player.getUniqueId(), Setting.AH_SORT));
        } catch (IllegalArgumentException unknown) {
            return Sort.PRICE_ASC;
        }
    }

    /** Fetch the first window, then build and show the window on the viewer's own thread. */
    void open() {
        loaded.clear();
        cursor = null;
        more = true;
        fetch(this::show);
    }

    private void show() {
        Window.builder()
                .setUpperGui(gui())
                .setTitle(MINI.deserialize(settings.menuTitle()))
                .setViewer(player)
                .build()
                .open();
    }

    PagedGui<Item> gui() {
        gui = PagedGui.ofItems(structure(), icons());
        gui.addPageChangeHandler((from, to) -> refillIfAtEnd());
        return gui;
    }

    /** Re-open with a type filter applied, from the filter sub-menu. Null shows everything. */
    void openFiltered(String type) {
        openFiltered(type == null ? null : Filter.type(type));
    }

    void openFiltered(Filter next) {
        this.filter = next;
        open();
    }

    /** As {@link #openFiltered(Filter)}, but runs {@code none} instead of showing an empty grid. */
    void openSearch(Filter next, Runnable none) {
        this.filter = next;
        loaded.clear();
        cursor = null;
        more = true;
        fetch(() -> {
            if (loaded.isEmpty()) {
                filter = null;
                none.run();
            } else {
                show();
            }
        });
    }

    Filter filter() {
        return filter;
    }

    // --- data ---

    private int windowSize() {
        return settings.slotsPerPage() * settings.pageBuffer();
    }

    /**
     * Load the next window and run {@code then} on the viewer's thread. The cursor advances from the
     * last row the query saw rather than the last that decoded, so a window of unreadable rows still
     * makes progress instead of stalling here forever.
     */
    private void fetch(Runnable then) {
        if (loading) {
            return;
        }
        loading = true;
        module.repository().browse(sort, filter, cursor, windowSize())
                .thenAccept(page -> Schedulers.entity(plugin, player, () -> {
                    loading = false;
                    loaded.addAll(page.listings());
                    if (page.next() != null) {
                        cursor = page.next();
                    }
                    more = page.more();
                    then.run();
                }, () -> loading = false))
                .exceptionally(error -> {
                    loading = false;
                    plugin.messages().send(player, "ah-unavailable");
                    plugin.getLogger().warning("Auction browse failed: " + error.getMessage());
                    return null;
                });
    }

    /** Sort, filter and refresh all discard what is loaded: a stale page may have sold or expired. */
    private void reload() {
        loaded.clear();
        cursor = null;
        more = true;
        fetch(() -> {
            gui.setContent(icons());
            gui.setPage(0);
        });
    }

    private void refillIfAtEnd() {
        if (!more || loading || gui.getPage() < gui.getPageCount() - 1) {
            return;
        }
        fetch(() -> gui.setContent(icons()));
    }

    // --- layout ---

    private Structure structure() {
        int rows = settings.menuRows();
        String[] pattern = new String[rows];
        Arrays.fill(pattern, 0, rows - 1, CONTENT_ROW);
        pattern[rows - 1] = NAV_ROW;

        return new Structure(pattern)
                .addIngredient('x', Markers.CONTENT_LIST_SLOT_HORIZONTAL)
                .addIngredient('#', Item.EMPTY)
                .addIngredient('<', previousButton())
                .addIngredient('>', nextButton())
                .addIngredient('S', sortButton())
                .addIngredient('F', filterButton())
                .addIngredient('Q', searchButton())
                .addIngredient('L', sellButton())
                .addIngredient('M', mailboxButton())
                .addIngredient('Y', myListingsButton())
                .addIngredient('H', historyButton());
    }

    private List<Item> icons() {
        List<Item> out = new ArrayList<>(loaded.size());
        for (Listing listing : loaded) {
            out.add(Item.builder()
                    .setItemProvider(new ItemWrapper(iconStack(listing)))
                    .addClickHandler(click -> Schedulers.entity(plugin, player,
                            () -> {
                                if (click.clickType().isRightClick() && ShulkerPreview.isShulker(listing.item())) {
                                    ShulkerPreview.open(plugin, player, listing, this::open);
                                } else {
                                    buyClicked(listing);
                                }
                            }, () -> { }))
                    .build());
        }
        return out;
    }

    /** FastBuy (AH17) skips the confirm window; the buy itself runs every refusal check either way. */
    private void buyClicked(Listing listing) {
        if (!plugin.settings().enabled(player.getUniqueId(), Setting.AH_FASTBUY)) {
            module.openBuyPrompt(player, listing);
            return;
        }
        module.buy(player, listing);
        Schedulers.entityLater(plugin, player, this::reload, () -> { }, 10L);
    }

    /**
     * The listing's own decoded stack, so enchantments and names show exactly as they will be
     * received.
     */
    private ItemStack iconStack(Listing listing) {
        ItemStack stack = listing.item().clone();
        ItemMeta meta = stack.getItemMeta();
        List<Component> lore = meta.lore() == null ? new ArrayList<>() : new ArrayList<>(meta.lore());
        lore.add(line("<dark_gray>"));
        lore.add(line("<gray>Price: <gold>" + module.economy().format(listing.price())));
        lore.add(line("<gray>Seller: <white>" + listing.sellerName()));
        lore.add(line("<gray>Amount: <white>" + listing.amount()));
        lore.add(line("<gray>Time left: <yellow>" + remaining(listing.expiresAt())));
        lore.add(line("<dark_gray>"));
        lore.add(line("<green>Click to buy"));
        if (ShulkerPreview.isShulker(listing.item())) {
            lore.add(line("<aqua>Right-click to see inside"));
        }
        if (player != null && player.hasPermission("hyzen.auction.admin")) {
            lore.add(line("<dark_gray>#" + listing.id() + " seller " + listing.seller()));
            lore.add(line("<dark_gray>payout " + module.economy().format(listing.sellerPayout())
                    + " listed " + listing.createdAt()));
        }
        meta.lore(lore);
        stack.setItemMeta(meta);
        return stack;
    }

    // --- nav ---

    /** Page 1 has no previous page, so its slot is Refresh there. */
    private Item previousButton() {
        return BoundItem.pagedBuilder()
                .setItemProvider((viewer, paged) -> paged.getPage() > 0
                        ? button(Material.ARROW, "<yellow>Previous page\n" + pageLine(paged))
                        : button(Material.ANVIL, "<yellow>Refresh\n" + pageLine(paged)
                                + "\n<dark_gray>Reload the newest listings"))
                .addClickHandler((item, paged, click) -> {
                    if (paged.getPage() > 0) {
                        paged.setPage(paged.getPage() - 1);
                    } else {
                        reload();
                    }
                })
                .build();
    }

    private String pageLine(PagedGui<?> paged) {
        if (loaded.isEmpty()) {
            return "<gray>Nothing listed" + (filter == null ? " yet." : " that matches.");
        }
        return "<gray>Page <white>" + (paged.getPage() + 1) + "<gray>/<white>" + paged.getPageCount()
                + (more ? "<gray>+" : "") + "<gray>, <white>" + loaded.size() + "<gray> listings";
    }

    /** Shown while another window can still be fetched, not only while one is already loaded. */
    private Item nextButton() {
        return BoundItem.pagedBuilder()
                .setItemProvider((viewer, paged) ->
                        hasNext(paged) ? button(Material.ARROW, "<yellow>Next page\n" + pageLine(paged)) : ItemProvider.EMPTY)
                .addClickHandler((item, paged, click) -> {
                    if (paged.getPage() < paged.getPageCount() - 1) {
                        paged.setPage(paged.getPage() + 1);
                    } else if (more) {
                        fetch(() -> {
                            gui.setContent(icons());
                            if (gui.getPage() < gui.getPageCount() - 1) {
                                gui.setPage(gui.getPage() + 1);
                            }
                        });
                    }
                })
                .build();
    }

    private boolean hasNext(PagedGui<?> paged) {
        return paged.getPage() < paged.getPageCount() - 1 || more;
    }

    private Item sortButton() {
        sortButton = Item.builder()
                .setItemProvider(viewer -> button(Material.CAULDRON,
                        "<yellow>Sort: <white>" + label(sort) + "\n<dark_gray>Click to change"))
                .addClickHandler(click -> {
                    sort = sort.next();
                    plugin.settings().set(player, Setting.AH_SORT, sort.name());
                    sortButton.notifyWindows();
                    reload();
                })
                .build();
        return sortButton;
    }

    private Item filterButton() {
        return Item.builder()
                .setItemProvider(viewer -> button(Material.HOPPER, filter == null
                        ? "<yellow>Filter: <white>everything\n<dark_gray>Click to pick a type"
                        : "<yellow>Filter: <white>" + describe(filter) + "\n<dark_gray>Click to change"))
                .addClickHandler(click -> {
                    // Opening a window from inside a click handler must not happen inline.
                    Schedulers.entity(plugin, player,
                            () -> new TypeFilterMenu(plugin, module, player, this).open(), () -> { });
                })
                .build();
    }

    private Item searchButton() {
        return Item.builder()
                .setItemProvider(button(Material.SPYGLASS,
                        "<yellow>Search\n<dark_gray>An item, a custom name,\n<dark_gray>or @player for a seller."))
                .addClickHandler(click -> Schedulers.entity(plugin, player,
                        () -> new SearchPrompt(plugin, module, player, this).open(), () -> { }))
                .build();
    }

    private Item sellButton() {
        return Item.builder()
                .setItemProvider(button(Material.EMERALD,
                        "<green>Sell an item\n<dark_gray>Pick it from your inventory."))
                .addClickHandler(click -> Schedulers.entity(plugin, player,
                        () -> new SellPickMenu(plugin, module, player).open(), () -> { }))
                .build();
    }

    private Item mailboxButton() {
        return Item.builder()
                .setItemProvider(button(Material.CHEST,
                        "<yellow>Your mailbox\n<gray>Items and money waiting for you."))
                .addClickHandler(click ->
                        Schedulers.entity(plugin, player, () -> module.openMailbox(player), () -> { }))
                .build();
    }

    private Item myListingsButton() {
        return Item.builder()
                .setItemProvider(button(Material.NAME_TAG,
                        "<yellow>Your listings\n<gray>See and cancel what you are selling."))
                .addClickHandler(click ->
                        Schedulers.entity(plugin, player, () -> module.openMyListings(player), () -> { }))
                .build();
    }

    private Item historyButton() {
        return Item.builder()
                .setItemProvider(button(Material.BOOK,
                        "<yellow>History\n<gray>What you sold, bought, and got back."))
                .addClickHandler(click -> Schedulers.entity(plugin, player,
                        () -> module.openHistory(player, () -> new AuctionMenu(plugin, module, player).open()),
                        () -> { }))
                .build();
    }

    // --- formatting ---

    static ItemProvider button(Material material, String nameAndLore) {
        String[] parts = nameAndLore.split("\n");
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(line(parts[0]));
        if (parts.length > 1) {
            List<Component> lore = new ArrayList<>(parts.length - 1);
            for (int i = 1; i < parts.length; i++) {
                lore.add(line(parts[i]));
            }
            meta.lore(lore);
        }
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        stack.setItemMeta(meta);
        return new ItemWrapper(stack);
    }

    static Component line(String miniMessage) {
        return MINI.deserialize(miniMessage).decoration(TextDecoration.ITALIC, false);
    }

    /** Player-typed text is escaped, so a name like {@code <red>} shows as typed. */
    static String describe(Filter filter) {
        if (filter.itemType() != null) {
            return pretty(filter.itemType());
        }
        String label = MINI.escapeTags(filter.label() == null ? "" : filter.label());
        return filter.byName() ? "named \"" + label + "\"" : "sold by " + label;
    }

    private static String label(Sort sort) {
        return switch (sort) {
            case PRICE_ASC -> "cheapest first";
            case PRICE_DESC -> "most expensive";
            case NEWEST -> "newest first";
            case OLDEST -> "oldest first";
        };
    }

    /** {@code minecraft:netherite_ingot} to {@code Netherite Ingot}. */
    static String pretty(String itemType) {
        String name = itemType.contains(":") ? itemType.substring(itemType.indexOf(':') + 1) : itemType;
        StringBuilder out = new StringBuilder(name.length());
        for (String word : name.split("_")) {
            if (word.isEmpty()) {
                continue;
            }
            if (!out.isEmpty()) {
                out.append(' ');
            }
            out.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
        }
        return out.toString();
    }

    static String remaining(Instant expiresAt) {
        Duration left = Duration.between(Instant.now(), expiresAt);
        if (left.isNegative()) {
            return "expired";
        }
        long hours = left.toHours();
        long minutes = left.toMinutesPart();
        if (hours > 0) {
            return hours + "h " + minutes + "m";
        }
        return Math.max(1, left.toMinutes()) + "m";
    }
}
