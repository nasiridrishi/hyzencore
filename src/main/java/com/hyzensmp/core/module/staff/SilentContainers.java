package com.hyzensmp.core.module.staff;

import com.destroystokyo.paper.event.block.BlockDestroyEvent;
import com.hyzensmp.core.HyzenCore;
import io.papermc.paper.event.entity.ItemTransportingEntityValidateTargetEvent;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Nameable;
import org.bukkit.block.Barrel;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.block.Container;
import org.bukkit.block.DoubleChest;
import org.bukkit.block.EnderChest;
import org.bukkit.block.ShulkerBox;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.NonNull;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/** Vanished players open containers through a copy synced every tick: the block's own open animates for everyone. */
final class SilentContainers implements Listener {

    /** Vanilla's container reach: block interaction range 4.5 plus 4, from the eye. */
    private static final double MAX_REACH_SQUARED = 8.5 * 8.5;

    private final HyzenCore plugin;
    private final Predicate<UUID> vanished;
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();

    SilentContainers(HyzenCore plugin, Predicate<UUID> vanished) {
        this.plugin = plugin;
        this.vanished = vanished;
    }

    /** Highest and ignoreCancelled, so a protection plugin's or CoreProtect inspector's refusal still stands. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onOpen(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        Block block = event.getClickedBlock();
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || block == null || !vanished.test(player.getUniqueId())
                || player.getGameMode() == GameMode.SPECTATOR) {
            return;
        }
        // Vanilla's rule: sneaking with anything in either hand uses the item, not the block.
        if (player.isSneaking() && !(player.getInventory().getItemInMainHand().isEmpty()
                && player.getInventory().getItemInOffHand().isEmpty())) {
            return;
        }
        BlockState state = block.getState(false);
        if (state instanceof EnderChest) {
            event.setCancelled(true);
            if (event.getHand() == EquipmentSlot.HAND) {
                // The player's own ender inventory, opened directly, has no block to animate.
                player.openInventory(player.getEnderChest());
            }
            return;
        }
        if (!(state instanceof Chest || state instanceof Barrel || state instanceof ShulkerBox)) {
            return;
        }
        event.setCancelled(true);
        if (event.getHand() != EquipmentSlot.HAND || sessions.containsKey(player.getUniqueId())) {
            return;
        }
        open(player, block, ((Container) state).getInventory());
    }

    private void open(Player player, Block block, Inventory real) {
        Session session = new Session(player, block.getType(), real, halvesOf(real, block));
        Inventory view = real.getType() == InventoryType.CHEST
                ? plugin.getServer().createInventory(session, real.getSize(), title(block, real))
                : plugin.getServer().createInventory(session, real.getType(), title(block, real));
        session.view = view;
        for (int slot = 0; slot < real.getSize(); slot++) {
            ItemStack item = real.getItem(slot);
            session.last[slot] = copy(item);
            view.setItem(slot, copy(item));
        }
        sessions.put(player.getUniqueId(), session);
        player.openInventory(view);
        if (player.getOpenInventory().getTopInventory().getHolder(false) != session) {
            sessions.remove(player.getUniqueId(), session);
            return;
        }
        session.task = player.getScheduler().runAtFixedRate(plugin, task -> sync(session), () -> end(session, true), 1L, 1L);
    }

    private static Component title(Block block, Inventory real) {
        if (block.getState(false) instanceof Nameable nameable && nameable.customName() != null) {
            return nameable.customName();
        }
        return real.getSize() == 54 ? Component.translatable("container.chestDouble")
                : Component.translatable(block.translationKey());
    }

    /** Each block of a double chest, or the one block, with the block entity's own inventory as it is now. */
    private static Map<Location, Inventory> halvesOf(Inventory real, Block clicked) {
        Map<Location, Inventory> halves = new HashMap<>();
        if (real.getHolder(false) instanceof DoubleChest pair) {
            for (InventoryHolder side : new InventoryHolder[]{pair.getLeftSide(false), pair.getRightSide(false)}) {
                if (side instanceof Chest chest) {
                    halves.put(chest.getBlock().getLocation(), chest.getBlockInventory());
                }
            }
        }
        halves.putIfAbsent(clicked.getLocation(), own(clicked.getState(false)));
        return halves;
    }

    private static Inventory own(BlockState state) {
        return state instanceof Chest chest ? chest.getBlockInventory() : state instanceof Container container ? container.getInventory() : null;
    }

    /** Every block still there with the same block entity, so a write cannot land in a stale or unloaded one. */
    private static boolean alive(Session session) {
        for (Map.Entry<Location, Inventory> half : session.halves.entrySet()) {
            Location at = half.getKey();
            if (!at.getWorld().isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4)) {
                return false;
            }
            Block block = at.getBlock();
            if (block.getType() != session.type || !Objects.equals(own(block.getState(false)), half.getValue())) {
                return false;
            }
        }
        return true;
    }

    /** Vanilla closes a container past its reach; a copy has no such check of its own. */
    private static boolean inReach(Session session) {
        Location at = session.blocks.iterator().next();
        Location eye = session.player.getEyeLocation();
        return eye.getWorld().equals(at.getWorld()) && eye.distanceSquared(at.toCenterLocation()) <= MAX_REACH_SQUARED;
    }

    // --- keeping the copy and the block in step ---

    /** Synced first, so each click works on the block's current contents and two writers can never both take one stack. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onClick(InventoryClickEvent event) {
        if (!sessions.isEmpty() && !syncAround(event.getView().getTopInventory())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onDrag(InventoryDragEvent event) {
        if (!sessions.isEmpty() && !syncAround(event.getView().getTopInventory())) {
            event.setCancelled(true);
        }
    }

    /** Syncs every view of the container behind {@code top}; false when {@code top} is a view whose block is gone. */
    private boolean syncAround(Inventory top) {
        Session clicked = top.getHolder(false) instanceof Session session ? session : null;
        if (clicked == null && !viewed(top)) {
            return true;
        }
        // The other views first, so their last click is in the block before the clicked view reads it.
        for (Session session : List.copyOf(sessions.values())) {
            if (session != clicked && (clicked != null ? session.overlaps(clicked) : session.covers(top))) {
                sync(session);
            }
        }
        if (clicked != null) {
            sync(clicked);
        }
        return clicked == null || !clicked.closed;
    }

    private void sync(Session session) {
        if (session.closed) {
            return;
        }
        if (!alive(session)) {
            // Removed or replaced by something we saw no event for: nothing left to write to, so nothing more is taken.
            plugin.getLogger().warning("Silent container at " + where(session) + " was removed while "
                    + session.player.getName() + " had it open; closed their view.");
            end(session, false);
            closeLater(session.player);
            return;
        }
        reconcile(session);
        if (!inReach(session)) {
            end(session, false);
            closeLater(session.player);
        }
    }

    private void reconcile(Session session) {
        Inventory real = session.real;
        Inventory view = session.view;
        List<String> changes = new ArrayList<>();
        for (int slot = 0; slot < real.getSize(); slot++) {
            ItemStack before = session.last[slot];
            ItemStack inReal = real.getItem(slot);
            ItemStack inView = view.getItem(slot);
            boolean realMoved = !same(inReal, before);
            boolean viewMoved = !same(inView, before);
            if (viewMoved && !realMoved) {
                real.setItem(slot, copy(inView));
                session.last[slot] = copy(inView);
                changes.add(describe(slot, before, inView));
            } else if (realMoved && !viewMoved) {
                view.setItem(slot, copy(inReal));
                session.last[slot] = copy(inReal);
            } else if (realMoved && !same(inReal, inView)) {
                // Both sides changed one slot in one tick; the block's copy is the one other players can see.
                plugin.getLogger().warning("Silent container conflict at " + where(session) + " slot " + slot + " for "
                        + session.player.getName() + ": kept " + name(inReal) + ", dropped the view's " + name(inView) + ".");
                view.setItem(slot, copy(inReal));
                session.last[slot] = copy(inReal);
            } else if (realMoved) {
                session.last[slot] = copy(inReal);
            }
        }
        if (!changes.isEmpty()) {
            // CoreProtect never sees a copy, so the staff edit is recorded here instead.
            plugin.getLogger().info("Silent container " + where(session) + " edited by " + session.player.getName()
                    + ": " + String.join("; ", changes));
        }
    }

    private void end(Session session, boolean flush) {
        if (session.closed) {
            return;
        }
        if (flush && alive(session)) {
            reconcile(session);
        }
        session.closed = true;
        sessions.remove(session.player.getUniqueId(), session);
        ScheduledTask task = session.task;
        if (task != null) {
            task.cancel();
        }
    }

    /** Next tick, and only if the ended view is still what they have open: closing inside a click event is unsafe. */
    private void closeLater(Player player) {
        player.getScheduler().run(plugin, task -> {
            if (player.getOpenInventory().getTopInventory().getHolder(false) instanceof Session session && session.closed) {
                player.closeInventory();
            }
        }, null);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onClose(InventoryCloseEvent event) {
        if (event.getInventory().getHolder(false) instanceof Session session) {
            end(session, true);
        }
    }

    /** Close every view now, writing back first. Called on disable. */
    void closeAll() {
        for (Session session : List.copyOf(sessions.values())) {
            end(session, true);
            session.player.closeInventory();
        }
    }

    // --- nothing else touches a block while it is being viewed ---

    /** Another player opening it gets the block itself; the staffer's view closes first, written back. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onOtherOpen(InventoryOpenEvent event) {
        if (sessions.isEmpty() || event.getInventory().getHolder(false) instanceof Session) {
            return;
        }
        for (Session session : List.copyOf(sessions.values())) {
            if (session.covers(event.getInventory()) && !session.player.equals(event.getPlayer())) {
                end(session, true);
                session.player.closeInventory();
                plugin.messages().send(session.player, "vanish-container-closed");
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onHopper(InventoryMoveItemEvent event) {
        if (!sessions.isEmpty() && (viewed(event.getSource()) || viewed(event.getDestination()))) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onGolem(ItemTransportingEntityValidateTargetEvent event) {
        if (!sessions.isEmpty() && viewed(event.getBlock().getLocation())) {
            event.setAllowed(false);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        flushAt(List.of(event.getBlock()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        flushAt(event.blockList());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        flushAt(event.blockList());
    }

    /** A piston destroys a shulker box it pushes, and its list holds the blocks it breaks as well as moves. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        flushAt(event.getBlocks());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        flushAt(event.getBlocks());
    }

    /** A wither or other mob breaking it, and Paper's catch-all for blocks destroyed without a player. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityChange(EntityChangeBlockEvent event) {
        flushAt(List.of(event.getBlock()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDestroy(BlockDestroyEvent event) {
        flushAt(List.of(event.getBlock()));
    }

    /** Before the block goes, so its drops carry what the staffer put in. */
    private void flushAt(List<Block> blocks) {
        if (sessions.isEmpty()) {
            return;
        }
        for (Block block : blocks) {
            Location at = block.getLocation();
            for (Session session : List.copyOf(sessions.values())) {
                if (session.blocks.contains(at)) {
                    end(session, true);
                    session.player.closeInventory();
                }
            }
        }
    }

    private boolean viewed(Inventory inventory) {
        for (Session session : sessions.values()) {
            if (session.covers(inventory)) {
                return true;
            }
        }
        return false;
    }

    private boolean viewed(Location at) {
        Location block = at.toBlockLocation();
        for (Session session : sessions.values()) {
            if (session.blocks.contains(block)) {
                return true;
            }
        }
        return false;
    }

    // --- helpers ---

    private static boolean same(ItemStack a, ItemStack b) {
        return Objects.equals(normal(a), normal(b));
    }

    private static ItemStack normal(ItemStack item) {
        return item == null || item.isEmpty() ? null : item;
    }

    private static ItemStack copy(ItemStack item) {
        return item == null || item.isEmpty() ? null : item.clone();
    }

    private static String name(ItemStack item) {
        return item == null || item.isEmpty() ? "nothing" : item.getAmount() + "x " + item.getType().getKey().getKey();
    }

    private static String describe(int slot, ItemStack before, ItemStack after) {
        return "slot " + slot + " " + name(before) + " -> " + name(after);
    }

    private static String where(Session session) {
        Location at = session.blocks.iterator().next();
        return at.getWorld().getName() + " " + at.getBlockX() + " " + at.getBlockY() + " " + at.getBlockZ();
    }

    /** One staffer's view of one container. The holder of the copy, so a close finds its session. */
    private static final class Session implements InventoryHolder {

        final Player player;
        final Material type;
        final Inventory real;
        final Map<Location, Inventory> halves;
        final Set<Location> blocks;
        final ItemStack[] last;
        Inventory view;
        volatile ScheduledTask task;
        boolean closed;

        Session(Player player, Material type, Inventory real, Map<Location, Inventory> halves) {
            this.player = player;
            this.type = type;
            this.real = real;
            this.halves = halves;
            this.blocks = halves.keySet();
            this.last = new ItemStack[real.getSize()];
        }

        boolean overlaps(Session other) {
            return other.blocks.stream().anyMatch(blocks::contains);
        }

        /** Whether {@code inventory} is this block's, or a half of it. */
        boolean covers(Inventory inventory) {
            Location at = inventory.getLocation();
            if (at == null) {
                return false;
            }
            if (inventory.getHolder(false) instanceof DoubleChest pair) {
                for (InventoryHolder side : new InventoryHolder[]{pair.getLeftSide(false), pair.getRightSide(false)}) {
                    if (side instanceof Chest chest && blocks.contains(chest.getBlock().getLocation())) {
                        return true;
                    }
                }
                return false;
            }
            return blocks.contains(at.toBlockLocation());
        }

        @Override
        public @NonNull Inventory getInventory() {
            return view;
        }
    }
}
