package com.hyzensmp.core.module.crates;

import com.hyzensmp.core.util.Schedulers;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import xyz.xenondevs.invui.gui.Gui;
import xyz.xenondevs.invui.item.Item;
import xyz.xenondevs.invui.item.ItemWrapper;
import xyz.xenondevs.invui.window.Window;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** The spin after a key is opened. Purely a show: the cosmetic is already committed, so closing early loses nothing. */
final class SpinMenu {

    private static final int[] DELAYS = {2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 5, 6, 8, 10};
    private static final int REEL_FIRST = 9;
    private static final int CENTRE = 4;

    private final CratesModule module;
    private final Player player;
    private final Catalogue.Cosmetic won;
    private final CrateRepository.Opened opened;
    private final List<Catalogue.Cosmetic> reel = new ArrayList<>();
    private final Gui gui = Gui.empty(9, 3);
    private Window window;
    private boolean announced;

    SpinMenu(CratesModule module, Player player, Catalogue catalogue, Catalogue.Cosmetic won, CrateRepository.Opened opened) {
        this.module = module;
        this.player = player;
        this.won = won;
        this.opened = opened;
        for (int i = 0; i < DELAYS.length + 9; i++) {
            reel.add(i == DELAYS.length + CENTRE ? won : catalogue.any());
        }
    }

    void start() {
        if (!player.isOnline()) {
            return;
        }
        for (int slot = 0; slot < 27; slot++) {
            gui.setItem(slot, Icons.filler());
        }
        Item pointer = Item.simple(Icons.icon(Material.HOPPER, "<yellow>Your cosmetic", List.of()));
        gui.setItem(CENTRE, pointer);
        gui.setItem(18 + CENTRE, pointer);
        show(0);
        window = Window.builder()
                .setUpperGui(gui)
                .setTitle(Icons.line(module.title("spin-title", "<dark_gray>Opening a key...")))
                .setViewer(player)
                .build();
        window.open();
        step(0);
    }

    private void show(int offset) {
        for (int i = 0; i < 9; i++) {
            Catalogue.Cosmetic cosmetic = reel.get(offset + i);
            gui.setItem(REEL_FIRST + i, Item.simple(Icons.cosmetic(cosmetic,
                    List.of(cosmetic.tier().color() + cosmetic.tier().label()), false)));
        }
    }

    private void step(int frame) {
        Schedulers.entityLater(module.plugin(), player, () -> {
            if (window == null || !window.isOpen()) {
                finish();
                return;
            }
            show(frame + 1);
            if (frame + 1 < DELAYS.length) {
                player.playSound(player, Sound.UI_BUTTON_CLICK, 0.4f, 1.6f);
                step(frame + 1);
            } else {
                land();
            }
        }, this::finish, DELAYS[frame]);
    }

    private void land() {
        boolean special = won.tier().id().equalsIgnoreCase(module.plugin().getConfig().getString("modules.crates.announce-tier", "legendary"));
        player.playSound(player, special && !opened.duplicate() ? Sound.UI_TOAST_CHALLENGE_COMPLETE : Sound.ENTITY_PLAYER_LEVELUP, 0.7f, 1f);
        List<String> lore = new ArrayList<>();
        lore.add(won.tier().color() + won.tier().label() + " <gray>" + Icons.kind(won).toLowerCase(Locale.ROOT));
        lore.add(opened.duplicate() ? "<yellow>You already had this one" : "<green>New! Wear it with /cosmetics");
        gui.setItem(REEL_FIRST + CENTRE, Item.simple(Icons.cosmetic(won, lore, true)));
        int left = opened.keys() == null ? 0 : opened.keys().total();
        if (left > 0) {
            gui.setItem(18 + 2, button(Material.ENDER_CHEST, "<gold>Open another", List.of("<gray>Keys left: <white>" + left),
                    () -> CrateMenu.open(module, player)));
        }
        gui.setItem(18 + 6, button(Material.ARROW, "<yellow>Back to crates", List.of(), () -> CrateMenu.show(module, player)));
        finish();
    }

    private void finish() {
        if (announced) {
            return;
        }
        announced = true;
        module.announce(player, won, opened);
    }

    private Item button(Material material, String title, List<String> lore, Runnable action) {
        return Item.builder()
                .setItemProvider(new ItemWrapper(Icons.icon(material, title, lore)))
                .addClickHandler(click -> Schedulers.entity(module.plugin(), player, action, () -> { }))
                .build();
    }
}
