package com.hyzensmp.core.module.crates;

import com.hyzensmp.core.settings.Setting;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import xyz.xenondevs.invui.gui.Gui;
import xyz.xenondevs.invui.item.Item;
import xyz.xenondevs.invui.item.ItemWrapper;
import xyz.xenondevs.invui.window.Window;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** {@code /cosmetics}: owned tags and trails, click one to wear it and again to take it off. Ownership read once when opened. */
final class CosmeticsMenu {

    private static final int TAGS_FIRST = 0;
    private static final int TRAILS_FIRST = 27;
    private static final int PER_KIND = 18;

    private final CratesModule module;
    private final Player viewer;
    private final Set<String> owned;
    private final List<Item> items = new ArrayList<>();

    private CosmeticsMenu(CratesModule module, Player viewer, Set<String> owned) {
        this.module = module;
        this.viewer = viewer;
        this.owned = owned;
    }

    static void show(CratesModule module, Player player) {
        module.repository().owned(player.getUniqueId())
                .thenAccept(owned -> Schedulers.entity(module.plugin(), player, () -> {
                    if (player.isOnline()) {
                        new CosmeticsMenu(module, player, owned).open();
                    }
                }, () -> { }))
                .exceptionally(error -> {
                    module.plugin().messages().send(player, "crates-unavailable");
                    module.plugin().getLogger().warning("Cosmetics menu for " + player.getName() + " failed: " + error.getMessage());
                    return null;
                });
    }

    private void open() {
        Catalogue catalogue = module.catalogue();
        Gui gui = Gui.empty(9, 6);
        place(gui, catalogue.of(Catalogue.Kind.TAG), TAGS_FIRST);
        place(gui, catalogue.of(Catalogue.Kind.TRAIL), TRAILS_FIRST);
        int tags = count(catalogue.of(Catalogue.Kind.TAG));
        int trails = count(catalogue.of(Catalogue.Kind.TRAIL));
        gui.setItem(45, action(Material.ARROW, "<yellow>Back to crates", List.of("<dark_gray>/crates"),
                () -> CrateMenu.show(module, viewer)));
        gui.setItem(47, action(Material.PAPER, "<yellow>Take off your tag", List.of(), () -> clear(Setting.COSMETIC_TAG)));
        gui.setItem(49, Item.simple(Icons.icon(Material.BOOK, "<gold>Your cosmetics", List.of(
                "<gray>Chat tags: <white>" + tags + "/" + catalogue.of(Catalogue.Kind.TAG).size(),
                "<gray>Trails: <white>" + trails + "/" + catalogue.of(Catalogue.Kind.TRAIL).size(),
                "<gray>Get more from <white>/crates"))));
        gui.setItem(51, action(Material.GLASS_BOTTLE, "<yellow>Turn your trail off", List.of(), () -> clear(Setting.COSMETIC_TRAIL)));
        Window.builder()
                .setUpperGui(gui)
                .setTitle(Icons.line(module.title("cosmetics-title", "<dark_gray>Your cosmetics")))
                .setViewer(viewer)
                .build()
                .open();
    }

    private int count(List<Catalogue.Cosmetic> cosmetics) {
        int n = 0;
        for (Catalogue.Cosmetic cosmetic : cosmetics) {
            if (owned.contains(cosmetic.id())) {
                n++;
            }
        }
        return n;
    }

    private void place(Gui gui, List<Catalogue.Cosmetic> cosmetics, int first) {
        int slot = first;
        for (Catalogue.Cosmetic cosmetic : cosmetics) {
            if (slot >= first + PER_KIND) {
                break;
            }
            gui.setItem(slot++, entry(cosmetic));
        }
    }

    private Item entry(Catalogue.Cosmetic cosmetic) {
        boolean has = owned.contains(cosmetic.id());
        Item item = Item.builder()
                .setItemProvider(ignored -> new ItemWrapper(render(cosmetic, has)))
                .addClickHandler(click -> Schedulers.entity(module.plugin(), viewer, () -> toggle(cosmetic, has), () -> { }))
                .build();
        items.add(item);
        return item;
    }

    private ItemStack render(Catalogue.Cosmetic cosmetic, boolean has) {
        List<String> lore = new ArrayList<>();
        lore.add(cosmetic.tier().color() + cosmetic.tier().label() + " <gray>" + Icons.kind(cosmetic).toLowerCase(Locale.ROOT));
        lore.add(Icons.preview(cosmetic, viewer.getName()));
        if (!has) {
            lore.add("<dark_gray>Locked. Open keys in /crates to get it.");
            return Icons.icon(Material.GRAY_DYE, "<gray>" + cosmetic.name(), lore);
        }
        boolean wearing = wearing(cosmetic);
        lore.add(wearing ? "<green>Wearing. Click to take it off." : "<yellow>Click to wear it.");
        return Icons.cosmetic(cosmetic, lore, wearing);
    }

    private boolean wearing(Catalogue.Cosmetic cosmetic) {
        return cosmetic.id().equals(module.plugin().settings().get(viewer.getUniqueId(), setting(cosmetic)));
    }

    private void toggle(Catalogue.Cosmetic cosmetic, boolean has) {
        if (!has) {
            module.plugin().messages().send(viewer, "cosmetics-locked", Messages.placeholder("cosmetic", cosmetic.name()));
            return;
        }
        boolean on = !wearing(cosmetic);
        module.equip(viewer, cosmetic, on);
        module.plugin().messages().send(viewer, on ? "cosmetics-equipped" : "cosmetics-removed",
                Messages.placeholder("cosmetic", cosmetic.name()));
        refresh();
    }

    private void clear(Setting setting) {
        module.plugin().settings().set(viewer, setting, "");
        module.plugin().messages().send(viewer, setting == Setting.COSMETIC_TAG ? "cosmetics-tag-off" : "cosmetics-trail-off");
        refresh();
    }

    private void refresh() {
        for (Item item : items) {
            item.notifyWindows();
        }
    }

    private static Setting setting(Catalogue.Cosmetic cosmetic) {
        return cosmetic.kind() == Catalogue.Kind.TAG ? Setting.COSMETIC_TAG : Setting.COSMETIC_TRAIL;
    }

    private Item action(Material material, String title, List<String> lore, Runnable action) {
        return Item.builder()
                .setItemProvider(new ItemWrapper(Icons.icon(material, title, lore)))
                .addClickHandler(click -> Schedulers.entity(module.plugin(), viewer, action, () -> { }))
                .build();
    }
}
