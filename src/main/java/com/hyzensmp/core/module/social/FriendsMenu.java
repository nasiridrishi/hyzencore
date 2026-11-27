package com.hyzensmp.core.module.social;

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
import java.util.List;
import java.util.UUID;

/** Read once when opened: online friends first, then offline ones, then requests waiting on you. */
final class FriendsMenu {

    private static final MiniMessage MINI = MiniMessage.miniMessage();
    private static final String CONTENT_ROW = "x x x x x x x x x";
    private static final String NAV_ROW = "< # # # i # # # >";

    private final HyzenCore plugin;
    private final FriendsModule module;
    private final Player viewer;
    private final FriendRepository.Overview overview;

    FriendsMenu(HyzenCore plugin, FriendsModule module, Player viewer, FriendRepository.Overview overview) {
        this.plugin = plugin;
        this.module = module;
        this.viewer = viewer;
        this.overview = overview;
    }

    void open() {
        if (!viewer.isOnline()) {
            return;
        }
        PagedGui<Item> gui = PagedGui.ofItems(new Structure(CONTENT_ROW, CONTENT_ROW, CONTENT_ROW, CONTENT_ROW, CONTENT_ROW, NAV_ROW)
                .addIngredient('x', Markers.CONTENT_LIST_SLOT_HORIZONTAL)
                .addIngredient('#', Item.EMPTY)
                .addIngredient('<', pageButton(-1))
                .addIngredient('>', pageButton(1))
                .addIngredient('i', Item.simple(info())), entries());
        Window.builder()
                .setUpperGui(gui)
                .setTitle(line(plugin.getConfig().getString("modules.friends.menu-title", "<dark_gray>Friends")))
                .setViewer(viewer)
                .build()
                .open();
    }

    private List<Item> entries() {
        List<Item> onlineHeads = new ArrayList<>();
        List<Item> offlineHeads = new ArrayList<>();
        for (FriendRepository.Entry friend : overview.friends()) {
            String name = friend.name() == null ? "?" : friend.name();
            Player other = Bukkit.getPlayer(friend.uuid());
            if (other != null && viewer.canSee(other)) {
                onlineHeads.add(Item.simple(head(friend.uuid(), name, "<green>" + name,
                        List.of("<green>Online", "<gray>Remove: <white>/friend remove " + name))));
            } else {
                offlineHeads.add(Item.simple(head(friend.uuid(), name, "<gray>" + name,
                        List.of("<dark_gray>Offline", "<gray>Last seen <white>" + ago(friend.when())))));
            }
        }
        List<Item> out = new ArrayList<>(onlineHeads);
        out.addAll(offlineHeads);
        for (FriendRepository.Entry request : overview.incoming()) {
            String name = request.name() == null ? "?" : request.name();
            out.add(Item.builder()
                    .setItemProvider(new ItemWrapper(head(request.uuid(), name, "<yellow>" + name,
                            List.of("<gray>Wants to be your friend", "<green>Left-click to accept", "<red>Right-click to deny"))))
                    .addClickHandler(click -> Schedulers.entity(plugin, viewer, () -> {
                        viewer.closeInventory();
                        if (click.clickType().isRightClick()) {
                            FriendCommand.deny(plugin, module, viewer, name);
                        } else {
                            FriendCommand.accept(plugin, module, viewer, name);
                        }
                    }, () -> { }))
                    .build());
        }
        return out;
    }

    private ItemStack info() {
        List<String> lore = new ArrayList<>();
        lore.add("<gray>Friends: <white>" + overview.friends().size() + "/" + module.maxFriends());
        if (!overview.incoming().isEmpty()) {
            lore.add("<yellow>" + overview.incoming().size() + " request(s) waiting");
        }
        lore.add("<gray>Add one: <white>/friend add \\<player>");
        lore.add("<gray>You are told when a friend joins or leaves.");
        return icon(Material.BOOK, "<yellow>Friends", lore);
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

    private static String ago(Instant when) {
        if (when == null) {
            return "a while ago";
        }
        Duration since = Duration.between(when, Instant.now());
        if (since.toMinutes() < 1) {
            return "just now";
        }
        if (since.toHours() < 1) {
            return since.toMinutes() + "m ago";
        }
        if (since.toDays() < 1) {
            return since.toHours() + "h ago";
        }
        return since.toDays() + "d ago";
    }

    private static ItemStack head(UUID uuid, String name, String title, List<String> lore) {
        ItemStack stack = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta meta = (SkullMeta) stack.getItemMeta();
        meta.setPlayerProfile(Bukkit.createProfile(uuid, name));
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
