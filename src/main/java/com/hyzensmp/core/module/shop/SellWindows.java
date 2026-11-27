package com.hyzensmp.core.module.shop;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.util.Schedulers;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** A plain chest rather than InvUI: vanilla moves items in the 45 content slots, we only guard the button row. */
final class SellWindows implements Listener {

    private final HyzenCore plugin;
    private final ShopModule shop;
    private final EconomyService economy;
    private final Component title;
    private final Map<UUID, SellWindow> open = new ConcurrentHashMap<>();

    SellWindows(HyzenCore plugin, ShopModule shop, EconomyService economy, String titleMiniMessage) {
        this.plugin = plugin;
        this.shop = shop;
        this.economy = economy;
        this.title = ShopMenu.line(titleMiniMessage);
    }

    void open(Player player) {
        SellWindow window = new SellWindow(plugin, shop, economy, player, title);
        open.put(player.getUniqueId(), window);
        InventoryView view = player.openInventory(window.getInventory());
        if (view == null || of(view) != window) {
            open.remove(player.getUniqueId(), window);
        }
    }

    /** Plugin disable: listeners no longer fire, so return the items before closing the windows. */
    void closeAll() {
        for (SellWindow window : new ArrayList<>(open.values())) {
            window.close();
            window.player().closeInventory();
        }
        open.clear();
    }

    private static SellWindow of(InventoryView view) {
        return view.getTopInventory().getHolder(false) instanceof SellWindow window ? window : null;
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onClick(InventoryClickEvent event) {
        SellWindow window = of(event.getView());
        if (window == null) {
            return;
        }
        if (window.closed() || event.getAction() == InventoryAction.UNKNOWN) {
            event.setCancelled(true);
            return;
        }
        int raw = event.getRawSlot();
        boolean top = raw >= 0 && raw < SellWindow.SIZE;
        if (top && raw >= SellWindow.CONTENT) {
            event.setCancelled(true);
            if (event.getClick() == ClickType.LEFT || event.getClick() == ClickType.RIGHT) {
                button(window, raw);
            }
            return;
        }
        if (event.getAction() == InventoryAction.COLLECT_TO_CURSOR && window.isButton(event.getCursor())) {
            event.setCancelled(true);
            return;
        }
        if (event.getAction() == InventoryAction.MOVE_TO_OTHER_INVENTORY && !top && event.getClickedInventory() != null) {
            boolean refusedElsewhere = event.isCancelled();
            event.setCancelled(true);
            if (!refusedElsewhere) {
                window.shiftIn(event.getClickedInventory(), event.getSlot());
            }
        }
        window.changed();
    }

    private void button(SellWindow window, int slot) {
        Player player = window.player();
        if (slot == SellWindow.CONFIRM_SLOT) {
            Schedulers.entity(plugin, player, window::confirm, () -> { });
        } else if (slot == SellWindow.CANCEL_SLOT) {
            Schedulers.entity(plugin, player, player::closeInventory, () -> { });
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onDrag(InventoryDragEvent event) {
        SellWindow window = of(event.getView());
        if (window == null) {
            return;
        }
        for (int raw : event.getRawSlots()) {
            if (window.closed() || (raw >= SellWindow.CONTENT && raw < SellWindow.SIZE)) {
                event.setCancelled(true);
                return;
            }
        }
        window.changed();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onClose(InventoryCloseEvent event) {
        SellWindow window = of(event.getView());
        if (window == null) {
            return;
        }
        window.close();
        open.remove(window.player().getUniqueId(), window);
    }

    // Before the combat module's quit handler, so a combat-logger's window items drop with the rest.
    @EventHandler(priority = EventPriority.LOWEST)
    public void onQuit(PlayerQuitEvent event) {
        SellWindow window = open.remove(event.getPlayer().getUniqueId());
        if (window != null) {
            window.close();
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        SellWindow window = open.get(player.getUniqueId());
        if (window == null || window.closed()) {
            return;
        }
        for (ItemStack stack : window.takeAll()) {
            if (event.getKeepInventory()) {
                event.getDrops().addAll(player.getInventory().addItem(stack).values());
            } else {
                event.getDrops().add(stack);
            }
        }
    }
}
