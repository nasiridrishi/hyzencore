package com.hyzensmp.core.module.crates;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import xyz.xenondevs.invui.gui.Gui;
import xyz.xenondevs.invui.item.Item;
import xyz.xenondevs.invui.item.ItemWrapper;
import xyz.xenondevs.invui.window.Window;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** {@code /crates}: what a key can give, the player's keys, and the buy and open buttons. Read once when opened. */
final class CrateMenu {

    private static final int PREVIEW_FIRST = 9;
    private static final int PREVIEW_LAST = 35;

    private final CratesModule module;
    private final HyzenCore plugin;
    private final Player viewer;
    private final CrateRepository.State state;
    private final Catalogue catalogue;

    private CrateMenu(CratesModule module, Player viewer, CrateRepository.State state) {
        this.module = module;
        this.plugin = module.plugin();
        this.viewer = viewer;
        this.state = state;
        this.catalogue = module.catalogue();
    }

    static void show(CratesModule module, Player player) {
        module.repository().state(player.getUniqueId())
                .thenAccept(state -> Schedulers.entity(module.plugin(), player, () -> {
                    if (player.isOnline()) {
                        new CrateMenu(module, player, state).open();
                    }
                }, () -> { }))
                .exceptionally(error -> fail(module, player, "menu", error));
    }

    private void open() {
        Gui gui = Gui.empty(9, 6);
        gui.setItem(4, Item.simple(info()));
        int slot = PREVIEW_FIRST;
        for (Catalogue.Cosmetic cosmetic : catalogue.all()) {
            if (slot > PREVIEW_LAST) {
                break;
            }
            gui.setItem(slot++, Item.simple(preview(cosmetic)));
        }
        BigDecimal price = module.keyPrice();
        EconomyService economy = module.economy();
        gui.setItem(47, button(Material.TRIPWIRE_HOOK, "<yellow>Buy 1 key",
                List.of("<gray>Costs <gold>" + economy.format(price), "<gray>You have <gold>" + economy.format(economy.balance(viewer.getUniqueId()))),
                () -> buy(module, viewer, 1)));
        gui.setItem(49, openButton());
        gui.setItem(51, button(Material.TRIPWIRE_HOOK, "<yellow>Buy 5 keys",
                List.of("<gray>Costs <gold>" + economy.format(price.multiply(BigDecimal.valueOf(5))),
                        "<gray>You have <gold>" + economy.format(economy.balance(viewer.getUniqueId()))),
                () -> buy(module, viewer, 5)));
        gui.setItem(53, button(Material.ARMOR_STAND, "<aqua>Your cosmetics",
                List.of("<gray>Pick the tag and trail you wear.", "<dark_gray>/cosmetics"),
                () -> CosmeticsMenu.show(module, viewer)));
        Window.builder()
                .setUpperGui(gui)
                .setTitle(Icons.line(module.title("menu-title", "<dark_gray>Crates")))
                .setViewer(viewer)
                .build()
                .open();
    }

    private ItemStack info() {
        List<String> lore = new ArrayList<>();
        lore.add("<gray>Every key gives one cosmetic:");
        lore.add("<gray>a chat tag or a trail.");
        lore.add("<gray>Cosmetics only. No gear, money or XP.");
        lore.add("<dark_gray>");
        lore.add("<gray>A duplicate gives back <gold>" + module.refundPercent() + "%</gold> of what");
        lore.add("<gray>you paid for that key. Free keys give nothing back.");
        if (complete()) {
            lore.add("<dark_gray>");
            lore.add("<green>You own every cosmetic.");
        }
        return Icons.icon(Material.CHEST, "<gold>Cosmetic crate", lore);
    }

    private boolean complete() {
        return !catalogue.empty() && state.owned().containsAll(catalogue.ids());
    }

    private ItemStack preview(Catalogue.Cosmetic cosmetic) {
        boolean owned = state.owned().contains(cosmetic.id());
        List<String> lore = new ArrayList<>();
        lore.add(cosmetic.tier().color() + cosmetic.tier().label() + " <gray>" + Icons.kind(cosmetic).toLowerCase(Locale.ROOT));
        lore.add(Icons.preview(cosmetic, viewer.getName()));
        lore.add("<gray>Chance: <white>" + Icons.percent(catalogue.chance(cosmetic)));
        lore.add(owned ? "<green>Owned" : "<dark_gray>Not owned yet");
        return Icons.cosmetic(cosmetic, lore, owned);
    }

    private Item openButton() {
        int keys = state.keys().total();
        List<String> lore = new ArrayList<>();
        lore.add("<gray>Your keys: <white>" + keys);
        if (state.keys().free() > 0) {
            lore.add("<dark_gray>" + state.keys().paid() + " bought, " + state.keys().free() + " free");
        }
        lore.add(complete() ? "<green>You own every cosmetic" : keys > 0 ? "<green>Click to open one" : "<gray>Buy a key first");
        return button(Material.ENDER_CHEST, "<gold>Open a key", lore, () -> open(module, viewer));
    }

    private Item button(Material material, String title, List<String> lore, Runnable action) {
        return Item.builder()
                .setItemProvider(new ItemWrapper(Icons.icon(material, title, lore)))
                .addClickHandler(click -> Schedulers.entity(plugin, viewer, action, () -> { }))
                .build();
    }

    static void buy(CratesModule module, Player player, int count) {
        HyzenCore plugin = module.plugin();
        UUID uuid = player.getUniqueId();
        Catalogue catalogue = module.catalogue();
        if (catalogue.empty()) {
            plugin.messages().send(player, "crates-empty");
            return;
        }
        if (!module.acquire(uuid)) {
            plugin.messages().send(player, "crates-busy");
            return;
        }
        BigDecimal price = module.keyPrice();
        EconomyService economy = module.economy();
        module.repository().buy(uuid, count, price, catalogue.ids(), economy).whenComplete((bought, error) -> {
            module.release(uuid);
            if (error != null) {
                fail(module, player, "buy", error);
                return;
            }
            switch (bought.outcome()) {
                case OK -> {
                    economy.refresh(uuid);
                    plugin.getLogger().info(player.getName() + " bought " + count + " crate key(s) for "
                            + price.multiply(BigDecimal.valueOf(count)).toPlainString() + ".");
                    plugin.messages().send(player, "crates-bought",
                            Messages.placeholder("keys", String.valueOf(count)),
                            Messages.placeholder("cost", economy.format(price.multiply(BigDecimal.valueOf(count)))),
                            Messages.placeholder("total", String.valueOf(bought.keys().total())));
                    Schedulers.entity(plugin, player, () -> player.playSound(player, Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.6f, 1.2f), () -> { });
                    show(module, player);
                }
                case INSUFFICIENT_FUNDS -> plugin.messages().send(player, "crates-insufficient",
                        Messages.placeholder("cost", economy.format(price.multiply(BigDecimal.valueOf(count)))),
                        Messages.placeholder("balance", economy.format(economy.balance(uuid))));
                case COMPLETE -> plugin.messages().send(player, "crates-complete");
                case NOT_READY -> plugin.messages().send(player, "economy-not-ready");
                default -> plugin.messages().send(player, "crates-unavailable");
            }
        });
    }

    /** The roll is made here but shown only after the open commits, so a failed open cannot be read as a reroll. */
    static void open(CratesModule module, Player player) {
        HyzenCore plugin = module.plugin();
        UUID uuid = player.getUniqueId();
        Catalogue catalogue = module.catalogue();
        Catalogue.Cosmetic rolled = catalogue.roll();
        if (rolled == null) {
            plugin.messages().send(player, "crates-empty");
            return;
        }
        if (!module.acquire(uuid)) {
            plugin.messages().send(player, "crates-busy");
            return;
        }
        module.open(player, rolled).whenComplete((opened, error) -> {
            module.release(uuid);
            if (error != null) {
                fail(module, player, "open", error);
                return;
            }
            switch (opened.outcome()) {
                case OK -> Schedulers.entity(plugin, player, () -> new SpinMenu(module, player, catalogue, rolled, opened).start(),
                        () -> module.announce(player, rolled, opened));
                case NO_KEYS -> plugin.messages().send(player, "crates-no-keys",
                        Messages.placeholder("price", module.economy().format(module.keyPrice())));
                case COMPLETE -> {
                    if (opened.returned().keys() == 0) {
                        plugin.messages().send(player, "crates-complete");
                    }
                    module.completed(player, opened.returned());
                }
                default -> plugin.messages().send(player, "crates-unavailable");
            }
        });
    }

    private static Void fail(CratesModule module, Player player, String what, Throwable error) {
        module.plugin().messages().send(player, "crates-unavailable");
        module.plugin().getLogger().warning("Crates " + what + " for " + player.getName() + " failed: " + error.getMessage());
        return null;
    }
}
