package com.hyzensmp.core.module.anticheat;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import com.hyzensmp.core.util.Teleports;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import xyz.xenondevs.invui.gui.Gui;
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
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** {@code /sus}: flagged players, then one player's checks, recent flags and the staff actions. */
final class SusMenu {

    private static final MiniMessage MINI = MiniMessage.miniMessage();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());
    private static final String CONTENT_ROW = "x x x x x x x x x";
    private static final String NAV_ROW = "< # # # S # # # >";
    private static final long CONFIRM_MILLIS = 5000L;

    enum Sort {
        RECENT("most recent first", Comparator.comparing(FlagLog.Suspect::lastAt).reversed()),
        FLAGS("most flags first", Comparator.comparingLong(FlagLog.Suspect::total).reversed()
                .thenComparing(Comparator.comparing(FlagLog.Suspect::lastAt).reversed()));

        final String label;
        final Comparator<FlagLog.Suspect> order;

        Sort(String label, Comparator<FlagLog.Suspect> order) {
            this.label = label;
            this.order = order;
        }
    }

    private final HyzenCore plugin;
    private final AnticheatModule module;
    private final Player viewer;
    private Sort sort = Sort.RECENT;
    private PagedGui<Item> gui;

    SusMenu(HyzenCore plugin, AnticheatModule module, Player viewer) {
        this.plugin = plugin;
        this.module = module;
        this.viewer = viewer;
    }

    // --- the list ---

    void open() {
        List<FlagLog.Suspect> suspects = module.log().suspects();
        if (suspects.isEmpty()) {
            plugin.messages().send(viewer, "sus-empty");
            return;
        }
        gui = PagedGui.ofItems(new Structure(CONTENT_ROW, CONTENT_ROW, CONTENT_ROW, CONTENT_ROW, CONTENT_ROW, NAV_ROW)
                .addIngredient('x', Markers.CONTENT_LIST_SLOT_HORIZONTAL)
                .addIngredient('#', Item.EMPTY)
                .addIngredient('<', pageButton(-1))
                .addIngredient('>', pageButton(1))
                .addIngredient('S', sortButton()), heads(suspects));
        Window.builder()
                .setUpperGui(gui)
                .setTitle(line("<dark_gray>Flagged players"))
                .setViewer(viewer)
                .build()
                .open();
    }

    private List<Item> heads(List<FlagLog.Suspect> suspects) {
        List<FlagLog.Suspect> sorted = new ArrayList<>(suspects);
        sorted.sort(sort.order);
        List<Item> out = new ArrayList<>(sorted.size());
        for (FlagLog.Suspect suspect : sorted) {
            List<String> lore = new ArrayList<>();
            lore.add(status(suspect.uuid()));
            lore.add("<gray>Flags: <white>" + suspect.total());
            int shown = 0;
            for (Map.Entry<String, Long> check : suspect.checks()) {
                if (shown++ == 4) {
                    lore.add("<dark_gray>  and " + (suspect.checks().size() - 4) + " more");
                    break;
                }
                lore.add("<dark_gray>- <white>" + check.getKey() + " <gray>x" + check.getValue());
            }
            lore.add("<gray>Last flag: <white>" + ago(suspect.lastAt()));
            lore.add("<dark_gray>");
            lore.add("<yellow>Click to review");
            out.add(Item.builder()
                    .setItemProvider(new ItemWrapper(head(suspect.uuid(), suspect.name(), "<red>" + suspect.name(), lore)))
                    .addClickHandler(click -> Schedulers.entity(plugin, viewer, () -> openPlayer(suspect.uuid()), () -> { }))
                    .build());
        }
        return out;
    }

    private Item sortButton() {
        Item[] self = new Item[1];
        self[0] = Item.builder()
                .setItemProvider(viewer -> icon(Material.HOPPER, "<yellow>Sort: <white>" + sort.label,
                        List.of("<gray>Click to switch")))
                .addClickHandler(click -> {
                    sort = sort == Sort.RECENT ? Sort.FLAGS : Sort.RECENT;
                    gui.setContent(heads(module.log().suspects()));
                    gui.setPage(0);
                    self[0].notifyWindows();
                })
                .build();
        return self[0];
    }

    private Item pageButton(int step) {
        String name = step > 0 ? "<yellow>Next page" : "<yellow>Previous page";
        return BoundItem.pagedBuilder()
                .setItemProvider((viewer, paged) -> {
                    int target = paged.getPage() + step;
                    return target >= 0 && target < paged.getPageCount() ? icon(Material.ARROW, name, List.of()) : ItemProvider.EMPTY;
                })
                .addClickHandler((item, paged, click) -> {
                    int target = paged.getPage() + step;
                    if (target >= 0 && target < paged.getPageCount()) {
                        paged.setPage(target);
                    }
                })
                .build();
    }

    // --- one player ---

    void openPlayer(UUID uuid) {
        FlagLog.Suspect suspect = module.log().suspect(uuid);
        if (suspect == null) {
            plugin.messages().send(viewer, "sus-unknown", Messages.placeholder("player", Bukkit.getOfflinePlayer(uuid).getName()));
            return;
        }
        Gui page = Gui.empty(9, 6);
        page.setItem(4, Item.simple(head(uuid, suspect.name(), "<red>" + suspect.name(),
                List.of(status(uuid), "<gray>Flags: <white>" + suspect.total(),
                        "<gray>Last flag: <white>" + ago(suspect.lastAt())))));

        int slot = 9;
        for (Map.Entry<String, Long> check : suspect.checks()) {
            if (slot == 18) {
                break;
            }
            page.setItem(slot++, Item.simple(icon(Material.BOOK, "<white>" + check.getKey() + " <gray>x" + check.getValue(),
                    List.of("<gray>Flags for this check in the window"))));
        }
        slot = 18;
        for (FlagLog.Flag flag : suspect.recent()) {
            if (slot == 36) {
                break;
            }
            List<String> lore = new ArrayList<>();
            lore.add("<gray>Source: <white>" + flag.source());
            if (AnticheatModule.GRIM_SOURCE.equals(flag.source())) {
                lore.add("<gray>Violation level: <white>" + String.format("%.1f", flag.vl()));
            }
            if (!flag.verbose().isBlank()) {
                for (String part : wrap(flag.verbose(), 40)) {
                    lore.add("<dark_gray>" + escape(part));
                }
            }
            lore.add("<gray>" + STAMP.format(flag.lastAt()) + " <dark_gray>(" + ago(flag.lastAt()) + ")");
            page.setItem(slot++, Item.simple(icon(Material.PAPER,
                    "<yellow>" + flag.check() + " <gray>x" + flag.flags(), lore)));
        }

        page.setItem(45, button(Material.ARROW, "<yellow>Back", List.of(), () -> open()));
        boolean online = Bukkit.getPlayer(uuid) != null;
        boolean manage = viewer.hasPermission(AnticheatModule.MANAGE);
        if (online) {
            if (manage) {
                page.setItem(47, button(Material.ENDER_PEARL, "<aqua>Teleport to " + suspect.name(), List.of(),
                        () -> teleport(uuid, suspect.name())));
            }
            if (viewer.hasPermission("hyzen.staff.totempop")) {
                page.setItem(48, button(Material.TOTEM_OF_UNDYING, "<gold>/totempop " + suspect.name(),
                        List.of("<gray>Pops their totem and times the re-equip.", "<gray>They get the totem back."),
                        () -> command("totempop " + suspect.name())));
            }
        }
        String reason = "Cheating (" + suspect.topCheck().replaceAll("\\s+", "") + ")";
        if (viewer.hasPermission("hyzen.staff.ban")) {
            page.setItem(50, banButton(suspect.name(), reason, "1d", Material.YELLOW_WOOL));
            page.setItem(51, banButton(suspect.name(), reason, "7d", Material.ORANGE_WOOL));
        }
        if (viewer.hasPermission("hyzen.staff.ban.permanent")) {
            page.setItem(52, banButton(suspect.name(), reason, "blacklist", Material.RED_WOOL));
        }
        if (manage) {
            page.setItem(53, clearButton(uuid, suspect.name()));
        }

        Window.builder()
                .setUpperGui(page)
                .setTitle(line("<dark_gray>Flags: " + suspect.name()))
                .setViewer(viewer)
                .build()
                .open();
    }

    private Item banButton(String name, String reason, String duration, Material material) {
        String line = "ban " + name + " " + reason + " " + duration;
        return button(material, "<red>Ban " + (duration.equals("blacklist") ? "permanently (blacklist)" : "for " + duration),
                List.of("<gray>Runs <white>/" + line), () -> {
                    plugin.getLogger().info("Anticheat: " + viewer.getName() + " ran /" + line + " from /sus.");
                    command(line);
                });
    }

    private Item clearButton(UUID uuid, String name) {
        long[] armedAt = {0L};
        Item[] self = new Item[1];
        self[0] = Item.builder()
                .setItemProvider(viewer -> System.currentTimeMillis() - armedAt[0] < CONFIRM_MILLIS
                        ? icon(Material.LAVA_BUCKET, "<red>Click again to clear", List.of("<gray>Deletes every flag on record for " + name + "."))
                        : icon(Material.BUCKET, "<red>Clear record", List.of("<gray>Deletes every flag on record for " + name + ".")))
                .addClickHandler(click -> {
                    long now = System.currentTimeMillis();
                    if (now - armedAt[0] >= CONFIRM_MILLIS) {
                        armedAt[0] = now;
                        self[0].notifyWindows();
                        return;
                    }
                    Schedulers.entity(plugin, viewer, () -> {
                        viewer.closeInventory();
                        clear(plugin, module, viewer, uuid, name);
                    }, () -> { });
                })
                .build();
        return self[0];
    }

    static void clear(HyzenCore plugin, AnticheatModule module, CommandSender staff, UUID uuid, String name) {
        if (!staff.hasPermission(AnticheatModule.MANAGE)) {
            plugin.messages().send(staff, "no-permission");
            return;
        }
        module.log().clear(uuid);
        plugin.getLogger().info("Anticheat: " + staff.getName() + " cleared the flags of " + name + ".");
        plugin.messages().send(staff, "sus-cleared", Messages.placeholder("player", name));
    }

    private void teleport(UUID uuid, String name) {
        Player target = Bukkit.getPlayer(uuid);
        viewer.closeInventory();
        if (!viewer.hasPermission(AnticheatModule.MANAGE)) {
            plugin.messages().send(viewer, "no-permission");
            return;
        }
        if (target == null) {
            plugin.messages().send(viewer, "sus-offline", Messages.placeholder("player", name));
            return;
        }
        Schedulers.entity(plugin, target, () -> {
            var destination = target.getLocation();
            Schedulers.entity(plugin, viewer, () -> Teleports.thenOnEntity(viewer, plugin, Teleports.to(viewer, destination),
                    ok -> plugin.messages().send(viewer, ok ? "sus-teleported" : "teleport-failed",
                            Messages.placeholder("player", name))), () -> { });
        }, () -> plugin.messages().send(viewer, "sus-offline", Messages.placeholder("player", name)));
    }

    private void command(String line) {
        viewer.closeInventory();
        viewer.performCommand(line);
    }

    private Item button(Material material, String name, List<String> lore, Runnable action) {
        return Item.builder()
                .setItemProvider(icon(material, name, lore))
                .addClickHandler(click -> Schedulers.entity(plugin, viewer, action, () -> { }))
                .build();
    }

    // --- rendering ---

    static String status(UUID uuid) {
        return Bukkit.getPlayer(uuid) != null ? "<green>Online" : "<gray>Offline";
    }

    private static ItemStack head(UUID uuid, String name, String title, List<String> lore) {
        ItemStack stack = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta meta = (SkullMeta) stack.getItemMeta();
        meta.setPlayerProfile(Bukkit.createProfile(uuid, name));
        decorate(meta, title, lore);
        stack.setItemMeta(meta);
        return stack;
    }

    private static ItemProvider icon(Material material, String title, List<String> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        decorate(meta, title, lore);
        stack.setItemMeta(meta);
        return new ItemWrapper(stack);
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

    private static String escape(String raw) {
        return MINI.escapeTags(raw);
    }

    private static List<String> wrap(String text, int width) {
        List<String> out = new ArrayList<>();
        String rest = text.strip();
        while (rest.length() > width && out.size() < 3) {
            int cut = rest.lastIndexOf(' ', width);
            cut = cut <= 0 ? width : cut;
            out.add(rest.substring(0, cut));
            rest = rest.substring(cut).strip();
        }
        if (!rest.isEmpty() && out.size() < 4) {
            out.add(rest);
        }
        return out;
    }

    static String ago(Instant when) {
        long seconds = Math.max(0, Duration.between(when, Instant.now()).toSeconds());
        if (seconds < 60) {
            return seconds + "s ago";
        }
        if (seconds < 3600) {
            return (seconds / 60) + "m ago";
        }
        return seconds < 86400 ? (seconds / 3600) + "h ago" : (seconds / 86400) + "d ago";
    }
}
