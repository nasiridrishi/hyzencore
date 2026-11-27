package com.hyzensmp.core.module.leaderboards;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Schedulers;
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
import xyz.xenondevs.invui.gui.Gui;
import xyz.xenondevs.invui.gui.Structure;
import xyz.xenondevs.invui.item.Item;
import xyz.xenondevs.invui.item.ItemWrapper;
import xyz.xenondevs.invui.window.Window;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;

/** Categories along the top, the top ten in the middle, periods along the bottom. Each click reopens it; board changes redraw it in place. */
final class LeaderboardMenu {

    private static final MiniMessage MINI = MiniMessage.miniMessage();
    private static final char[] CATEGORY_KEYS = {'a', 'b', 'c', 'd'};
    private static final char[] PERIOD_KEYS = {'e', 'f', 'g', 'h'};
    private static final String RANK_KEYS = "1234567890";
    private static final Material[] PERIOD_ICONS = {Material.SUNFLOWER, Material.BOOK, Material.FILLED_MAP, Material.NETHER_STAR};

    private final HyzenCore plugin;
    private final LeaderboardsModule module;
    private final Player viewer;
    private final Category category;
    private final Period period;
    private final List<Item> redrawn = new ArrayList<>();
    private Window window;

    LeaderboardMenu(HyzenCore plugin, LeaderboardsModule module, Player viewer, Category category, Period period) {
        this.plugin = plugin;
        this.module = module;
        this.viewer = viewer;
        this.category = category;
        this.period = period;
    }

    void open() {
        Structure structure = new Structure(
                "# a # b # c # d #",
                "# # # # # # # # #",
                "# # 1 2 3 4 5 # #",
                "# # 6 7 8 9 0 # #",
                "# # # Y # R # # #",
                "# e # f # g # h #")
                .addIngredient('#', Item.EMPTY);
        Category[] categories = Category.values();
        for (int i = 0; i < categories.length; i++) {
            structure.addIngredient(CATEGORY_KEYS[i], categoryButton(categories[i]));
        }
        Period[] periods = Period.values();
        for (int i = 0; i < periods.length; i++) {
            structure.addIngredient(PERIOD_KEYS[i], periodButton(periods[i], PERIOD_ICONS[i]));
        }
        for (int rank = 1; rank <= RANK_KEYS.length(); rank++) {
            int place = rank;
            structure.addIngredient(RANK_KEYS.charAt(rank - 1), live(() -> rankIcon(board(), place)));
        }
        structure.addIngredient('Y', live(() -> ownIcon(board())));
        structure.addIngredient('R', live(this::clockIcon));
        window = Window.builder()
                .setUpperGui(Gui.of(structure))
                .setTitle(line("<dark_gray>Top " + category.label.toLowerCase(Locale.ROOT) + " " + period.phrase))
                .setViewer(viewer)
                .addCloseHandler(reason -> module.closed(this))
                .build();
        window.open();
        module.opened(this);
    }

    /** Re-reads the board into the open window. Call on the viewer's thread. */
    void redraw() {
        if (window == null || !window.isOpen()) {
            module.closed(this);
            return;
        }
        redrawn.forEach(Item::notifyWindows);
    }

    Player viewer() {
        return viewer;
    }

    Category category() {
        return category;
    }

    Period period() {
        return period;
    }

    private Boards.Board board() {
        return module.boards().get(category, period);
    }

    private Item live(Supplier<ItemStack> render) {
        Item item = Item.simple(who -> new ItemWrapper(render.get()));
        redrawn.add(item);
        return item;
    }

    private Item categoryButton(Category option) {
        boolean showing = option == category;
        return Item.builder()
                .setItemProvider(new ItemWrapper(icon(option.icon, "<yellow>" + option.label,
                        List.of(showing ? "<green>Showing" : "<gray>Click to show"), showing)))
                .addClickHandler(click -> reopen(option, period))
                .build();
    }

    private Item periodButton(Period option, Material material) {
        boolean showing = option == period;
        List<String> lore = new ArrayList<>();
        lore.add("<gray>" + option.schedule());
        lore.add(showing ? "<green>Showing" : "<gray>Click to show");
        return Item.builder()
                .setItemProvider(new ItemWrapper(icon(material, "<yellow>" + option.label, lore, showing)))
                .addClickHandler(click -> reopen(category, option))
                .build();
    }

    private void reopen(Category nextCategory, Period nextPeriod) {
        if (nextCategory == category && nextPeriod == period) {
            return;
        }
        Schedulers.entity(plugin, viewer, () -> new LeaderboardMenu(plugin, module, viewer, nextCategory, nextPeriod).open(), () -> { });
    }

    private ItemStack rankIcon(Boards.Board board, int rank) {
        Boards.Entry entry = board.at(rank);
        if (entry == null) {
            return icon(Material.GRAY_STAINED_GLASS_PANE, "<dark_gray>#" + rank + " Nobody yet", List.of(), false);
        }
        List<String> lore = new ArrayList<>();
        lore.add("<gold>" + module.format(category, entry.value()));
        if (entry.uuid().equals(viewer.getUniqueId())) {
            lore.add("<green>That's you");
        }
        String name = module.name(entry);
        return head(entry.uuid(), name, "<yellow>#" + rank + " <white>" + name, lore);
    }

    private ItemStack ownIcon(Boards.Board board) {
        if (module.isExempt(viewer)) {
            return head(viewer.getUniqueId(), viewer.getName(), "<gray>You are hidden from leaderboards",
                    List.of("<dark_gray>Staff are not ranked"));
        }
        int rank = board.rankOf(viewer.getUniqueId());
        BigDecimal value = rank == 0 ? BigDecimal.ZERO : board.at(rank).value();
        String title = rank == 0 ? "<yellow>Your rank: <gray>not placed" : "<yellow>Your rank: <white>#" + rank;
        return head(viewer.getUniqueId(), viewer.getName(), title,
                List.of("<gold>" + module.format(category, value) + " <gray>" + period.phrase));
    }

    private ItemStack clockIcon() {
        String in = module.resetsIn(period);
        List<String> lore = new ArrayList<>();
        lore.add("<gray>" + period.schedule());
        lore.add("<dark_gray>Updates live");
        return icon(Material.CLOCK, in == null ? "<yellow>Never resets" : "<yellow>Resets in <white>" + in, lore, false);
    }

    private static ItemStack head(UUID uuid, String name, String title, List<String> lore) {
        ItemStack stack = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta meta = (SkullMeta) stack.getItemMeta();
        meta.setPlayerProfile(Bukkit.createProfile(uuid, name));
        decorate(meta, title, lore, false);
        stack.setItemMeta(meta);
        return stack;
    }

    private static ItemStack icon(Material material, String title, List<String> lore, boolean glint) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        decorate(meta, title, lore, glint);
        stack.setItemMeta(meta);
        return stack;
    }

    private static void decorate(ItemMeta meta, String title, List<String> lore, boolean glint) {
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
    }

    private static Component line(String miniMessage) {
        return MINI.deserialize(miniMessage).decoration(TextDecoration.ITALIC, false);
    }
}
