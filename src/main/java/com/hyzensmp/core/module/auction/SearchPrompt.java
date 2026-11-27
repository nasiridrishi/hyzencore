package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.auction.AuctionRepository.Filter;
import com.hyzensmp.core.module.auction.AuctionRepository.TypeCount;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import xyz.xenondevs.invui.gui.Gui;
import xyz.xenondevs.invui.gui.Structure;
import xyz.xenondevs.invui.item.Item;
import xyz.xenondevs.invui.item.ItemProvider;
import xyz.xenondevs.invui.item.ItemWrapper;
import xyz.xenondevs.invui.window.AnvilWindow;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

/** Search picks an item type, a custom name or a seller ({@code @name}); each one browse filter riding its own index. */
final class SearchPrompt {

    private static final MiniMessage MINI = MiniMessage.miniMessage();

    // Bounded by the material count, not the listing count: this is a grouped read over a partial
    // index. Sized to cover every material so a match can never be hidden by truncation.
    private static final int TYPE_LIMIT = 4096;
    static final int NAMED_CAP = 1000;
    private static final int MAX_WORDS = 6;
    private static final Pattern COLOUR = Pattern.compile("(?i)\u00a7[0-9a-fk-orx]|(?<=^|\\s)(&[0-9a-fk-or])+");

    private final HyzenCore plugin;
    private final AuctionModule module;
    private final Player player;
    private final AuctionMenu parent;

    private String typed = "";
    private Item confirm;

    SearchPrompt(HyzenCore plugin, AuctionModule module, Player player, AuctionMenu parent) {
        this.plugin = plugin;
        this.module = module;
        this.player = player;
        this.parent = parent;
    }

    void open() {
        AnvilWindow.builder()
                .setUpperGui(gui())
                .setTitle(MINI.deserialize(module.settings().searchTitle()))
                .setViewer(player)
                .setTextFieldAlwaysEnabled(true)
                .setResultAlwaysValid(true)
                .addRenameHandler(text -> {
                    typed = text == null ? "" : text;
                    confirm.notifyWindows();
                })
                .build()
                .open();
    }

    /** Slot 0 stays empty: the client prefills the rename field from the first input's name. */
    Gui gui() {
        confirm = confirmButton();
        return Gui.of(new Structure("# H C")
                .addIngredient('#', Item.EMPTY)
                .addIngredient('H', new ItemWrapper(hintStack()))
                .addIngredient('C', confirm));
    }

    private Item confirmButton() {
        return Item.builder()
                .setItemProvider(viewer -> confirmIcon())
                .addClickHandler(click -> {
                    String query = typed;
                    Schedulers.entity(plugin, player,
                            () -> resolve(plugin, module, player, parent, query), () -> { });
                })
                .build();
    }

    private ItemProvider confirmIcon() {
        if (typed.isBlank()) {
            return icon(Material.GRAY_DYE, "<gray>Type an item name",
                    "<dark_gray>Leave it empty to clear the filter.");
        }
        if (typed.trim().startsWith("@")) {
            return icon(Material.LIME_DYE, "<green>Listings by <white>" + MINI.escapeTags(typed.trim().substring(1).trim()),
                    "<dark_gray>Everything that player is selling.");
        }
        return icon(Material.LIME_DYE, "<green>Search for <white>" + MINI.escapeTags(typed),
                "<dark_gray>Item types and custom names on sale.");
    }

    private static ItemStack hintStack() {
        return named(Material.SPYGLASS, "<yellow>Search",
                "<gray>Type above, for example <white>diamond sword",
                "<gray>A custom name works too, like <white>excalibur",
                "<gray>Start with <white>@</white> for a seller: <white>@Notch",
                "<dark_gray>Partial words work.");
    }

    // --- resolution, shared with /ah search ---

    /** One match goes straight to the results; several, or types and custom names both, offer the picker. */
    static void resolve(HyzenCore plugin, AuctionModule module, Player player,
                        AuctionMenu parent, String query) {
        String trimmed = query == null ? "" : query.trim();
        if (trimmed.isBlank()) {
            parent.openFiltered((Filter) null);
            return;
        }
        if (trimmed.startsWith("@")) {
            seller(plugin, player, parent, trimmed.substring(1).trim());
            return;
        }
        List<String> words = nameWords(trimmed);
        CompletableFuture<Integer> named = words.isEmpty()
                ? CompletableFuture.completedFuture(0) : module.repository().namedCount(words, NAMED_CAP);
        module.repository().distinctTypes(TYPE_LIMIT)
                .thenCombine(named, (types, count) -> {
                    List<TypeCount> hits = match(trimmed, types);
                    Schedulers.entity(plugin, player, () -> show(plugin, module, player, parent,
                            trimmed, hits, count == 0 ? null : Filter.named(words, trimmed), count), () -> { });
                    return null;
                })
                .exceptionally(error -> {
                    plugin.messages().send(player, "ah-unavailable");
                    plugin.getLogger().warning("Auction search failed: " + error.getMessage());
                    return null;
                });
    }

    private static void show(HyzenCore plugin, AuctionModule module, Player player,
                             AuctionMenu parent, String query, List<TypeCount> hits, Filter named, int namedCount) {
        if (hits.isEmpty() && named == null) {
            // Not "no such item": the player asked for something nobody has listed, and saying
            // otherwise reads as a broken search.
            plugin.messages().send(player, "ah-search-none", Messages.placeholder("query", query));
            parent.open();
            return;
        }
        if (named == null && hits.size() == 1) {
            parent.openFiltered(hits.getFirst().itemType());
            return;
        }
        if (hits.isEmpty()) {
            parent.openFiltered(named);
            return;
        }
        new TypeFilterMenu(plugin, module, player, parent)
                .open(hits, "<dark_gray>Matches for \"" + MINI.escapeTags(query) + "\"", named, namedCount);
    }

    /** {@code /ah seller <name>} and {@code @name}: by uuid when the server knows the name, else by the name stored on the listing. */
    static void seller(HyzenCore plugin, Player player, AuctionMenu parent, String name) {
        if (name.isEmpty() || name.contains(" ")) {
            plugin.messages().send(player, "ah-seller-usage");
            return;
        }
        UUID uuid = null;
        String shown = name;
        Player online = Bukkit.getPlayerExact(name);
        OfflinePlayer known = online != null ? online : Bukkit.getOfflinePlayerIfCached(name);
        if (known != null) {
            uuid = known.getUniqueId();
            shown = known.getName() == null ? name : known.getName();
        }
        String label = shown;
        parent.openSearch(Filter.seller(uuid, label), () -> {
            plugin.messages().send(player, "ah-seller-none", Messages.placeholder("player", label));
            parent.open();
        });
    }

    /** Words of a custom-name search: lower case, colour codes dropped, split on spaces only so symbols still match. */
    static List<String> nameWords(String query) {
        List<String> out = new ArrayList<>();
        for (String part : COLOUR.matcher(query).replaceAll("").toLowerCase(Locale.ROOT).split("\\s+")) {
            if (!part.isEmpty() && out.size() < MAX_WORDS) {
                out.add(part);
            }
        }
        return out;
    }

    /** Types whose name contains every word of the query, best match first. */
    static List<TypeCount> match(String query, List<TypeCount> types) {
        List<String> words = words(query);
        if (words.isEmpty()) {
            return List.of();
        }
        String joined = String.join(" ", words);
        List<TypeCount> hits = new ArrayList<>();
        for (TypeCount type : types) {
            if (containsAll(name(type), words)) {
                hits.add(type);
            }
        }
        hits.sort(Comparator.<TypeCount>comparingInt(type -> rank(name(type), joined))
                .thenComparing(Comparator.comparingInt(TypeCount::count).reversed())
                .thenComparing(TypeCount::itemType));
        return hits;
    }

    private static String name(TypeCount type) {
        return AuctionMenu.pretty(type.itemType()).toLowerCase(Locale.ROOT);
    }

    private static boolean containsAll(String name, List<String> words) {
        for (String word : words) {
            if (!name.contains(word)) {
                return false;
            }
        }
        return true;
    }

    private static int rank(String name, String joined) {
        if (name.equals(joined)) {
            return 0;
        }
        return name.startsWith(joined) ? 1 : 2;
    }

    private static List<String> words(String query) {
        List<String> out = new ArrayList<>();
        for (String part : query.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (!part.isEmpty()) {
                out.add(part);
            }
        }
        return out;
    }

    // --- rendering ---

    private static ItemProvider icon(Material material, String name, String... lore) {
        return new ItemWrapper(named(material, name, lore));
    }

    private static ItemStack named(Material material, String name, String... lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(line(name));
        List<Component> lines = new ArrayList<>(lore.length);
        for (String text : lore) {
            lines.add(line(text));
        }
        meta.lore(lines);
        stack.setItemMeta(meta);
        return stack;
    }

    private static Component line(String miniMessage) {
        return MINI.deserialize(miniMessage).decoration(TextDecoration.ITALIC, false);
    }
}
