package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Buy orders (AH19): a buyer's money is held on the order and sellers are paid from it as they deliver. */
final class BuyOrders {

    private final ActionLock locks = new ActionLock(10_000L);

    private final HyzenCore plugin;
    private final AuctionModule module;
    private final OrderRepository repository;
    private final OrderSettings settings;

    BuyOrders(HyzenCore plugin, AuctionModule module, OrderRepository repository, OrderSettings settings) {
        this.plugin = plugin;
        this.module = module;
        this.repository = repository;
        this.settings = settings;
    }

    OrderRepository repository() {
        return repository;
    }

    OrderSettings settings() {
        return settings;
    }

    private EconomyService economy() {
        return module.economy();
    }

    // --- placing ---

    /** {@code wanted} is reduced to its template here, so nothing but material, enchantments and effect is stored. */
    void create(Player player, ItemStack wanted, int amount, BigDecimal unitPrice) {
        if (refused(player)) {
            return;
        }
        if (module.settings().blockedItems().contains(wanted.getType())) {
            plugin.messages().send(player, "order-blocked-item",
                    Messages.placeholder("item", AuctionMenu.pretty(wanted.getType().getKey().toString())));
            return;
        }
        if (amount < 1 || amount > maxAmount(wanted)) {
            plugin.messages().send(player, "order-amount-bounds",
                    Messages.placeholder("max", String.valueOf(maxAmount(wanted))));
            return;
        }
        BigDecimal total = unitPrice.multiply(BigDecimal.valueOf(amount));
        if (total.compareTo(settings.maxTotal()) > 0) {
            plugin.messages().send(player, "order-total-too-high",
                    Messages.placeholder("max", economy().format(settings.maxTotal())));
            return;
        }
        if (!economy().has(player.getUniqueId(), total)) {
            insufficient(player, total);
            return;
        }
        if (!locks.acquire(player.getUniqueId())) {
            plugin.messages().send(player, "ah-busy");
            return;
        }
        ItemStack template = OrderMatch.template(wanted);
        String item = AuctionMenu.pretty(template.getType().getKey().toString());
        repository.create(player.getUniqueId(), player.getName(), template, unitPrice, amount,
                Instant.now().plus(settings.duration()), settings.maxActive(), economy())
                .whenComplete((created, error) -> {
                    locks.release(player.getUniqueId());
                    if (error != null) {
                        unavailable(player, "create", error);
                        return;
                    }
                    switch (created.outcome()) {
                        case CAP -> plugin.messages().send(player, "order-cap",
                                Messages.placeholder("cap", String.valueOf(settings.maxActive())));
                        case INSUFFICIENT_FUNDS -> insufficient(player, total);
                        default -> {
                            economy().refresh(player.getUniqueId());
                            plugin.getLogger().info("Buy order placed: order=" + created.id() + " buyer="
                                    + player.getUniqueId() + " item=" + OrderMatch.key(template) + " x" + amount
                                    + " each=" + unitPrice.toPlainString());
                            plugin.messages().send(player, "order-created",
                                    Messages.placeholder("id", String.valueOf(created.id())),
                                    Messages.placeholder("amount", String.valueOf(amount)),
                                    Messages.placeholder("item", item),
                                    Messages.placeholder("price", economy().format(unitPrice)),
                                    Messages.placeholder("total", economy().format(total)));
                        }
                    }
                });
    }

    /** A full inventory of it at most, so one order cannot bury the buyer's mailbox in single items. */
    int maxAmount(ItemStack wanted) {
        return Math.min(settings.maxAmount(), 36 * wanted.getMaxStackSize());
    }

    private void insufficient(Player player, BigDecimal total) {
        plugin.messages().send(player, "order-insufficient",
                Messages.placeholder("total", economy().format(total)),
                Messages.placeholder("balance", economy().format(economy().balance(player.getUniqueId()))));
    }

    // --- delivering ---

    /** Seller's thread; 0 means as many as fit. */
    void fill(Player player, BuyOrder order, int requested) {
        if (refused(player)) {
            return;
        }
        if (order == null || !order.open()) {
            plugin.messages().send(player, "order-gone");
            return;
        }
        if (order.buyer().equals(player.getUniqueId())) {
            plugin.messages().send(player, "order-own");
            return;
        }
        int want = requested > 0 ? Math.min(requested, order.remaining()) : order.remaining();
        PlayerInventory inventory = player.getInventory();
        ItemStack[] storage = inventory.getStorageContents();
        Map<Integer, Integer> picks = new HashMap<>();
        int found = 0;
        for (int slot = 0; slot < storage.length && found < want; slot++) {
            if (fits(storage[slot], order)) {
                int take = Math.min(storage[slot].getAmount(), want - found);
                picks.put(slot, take);
                found += take;
            }
        }
        String item = AuctionMenu.pretty(order.itemType());
        if (found == 0) {
            plugin.messages().send(player, "order-nothing-to-deliver", Messages.placeholder("item", item));
            return;
        }
        if (!locks.acquire(player.getUniqueId())) {
            plugin.messages().send(player, "ah-busy");
            return;
        }

        List<ItemStack> taken = new ArrayList<>();
        picks.forEach((slot, take) -> {
            ItemStack stack = inventory.getItem(slot);
            ItemStack part = stack.clone();
            part.setAmount(take);
            taken.add(part);
            if (stack.getAmount() == take) {
                inventory.setItem(slot, null);
            } else {
                stack.setAmount(stack.getAmount() - take);
                inventory.setItem(slot, stack);
            }
        });
        // Written now, so a crash after the commit cannot restore the handed-in items from an older save.
        player.saveData();
        List<ItemStack> parcels = merge(taken);
        List<OrderRepository.Parcel> encoded = parcels.stream().map(OrderRepository.Parcel::of).toList();
        int delivered = found;
        plugin.getLogger().info("Buy order fill: order=" + order.id() + " seller=" + player.getUniqueId()
                + " amount=" + delivered);

        repository.fill(order.id(), player.getUniqueId(), delivered, encoded, module.settings(), economy())
                .whenComplete((filled, error) -> {
                    locks.release(player.getUniqueId());
                    if (error != null) {
                        giveBack(player, parcels);
                        unavailable(player, "fill " + order.id(), error);
                        return;
                    }
                    switch (filled.outcome()) {
                        case OK -> delivered(player, order, delivered, filled);
                        case OWN -> {
                            giveBack(player, parcels);
                            plugin.messages().send(player, "order-own");
                        }
                        case CHANGED -> {
                            giveBack(player, parcels);
                            plugin.messages().send(player, "order-changed");
                        }
                        default -> {
                            giveBack(player, parcels);
                            plugin.messages().send(player, "order-gone");
                        }
                    }
                });
    }

    private void delivered(Player seller, BuyOrder order, int amount, OrderRepository.Filled filled) {
        economy().refresh(seller.getUniqueId());
        String item = AuctionMenu.pretty(order.itemType());
        plugin.messages().send(seller, "order-delivered",
                Messages.placeholder("amount", String.valueOf(amount)),
                Messages.placeholder("item", item),
                Messages.placeholder("player", filled.buyerName()),
                Messages.placeholder("paid", economy().format(filled.paid())));
        Player buyer = plugin.getServer().getPlayer(filled.buyer());
        if (buyer == null) {
            return;
        }
        plugin.messages().send(buyer, "order-received",
                Messages.placeholder("player", seller.getName()),
                Messages.placeholder("amount", String.valueOf(amount)),
                Messages.placeholder("item", item),
                Messages.placeholder("id", String.valueOf(order.id())));
        if (filled.complete()) {
            plugin.messages().send(buyer, "order-complete",
                    Messages.placeholder("id", String.valueOf(order.id())),
                    Messages.placeholder("item", item));
        }
    }

    boolean fits(ItemStack stack, BuyOrder order) {
        return stack != null && !stack.getType().isAir()
                && OrderMatch.key(stack).equals(order.matchKey())
                && OrderMatch.deliverable(stack, module.settings());
    }

    /** How many of each match key the player could hand in right now. */
    Map<String, Integer> holdings(Player player) {
        Map<String, Integer> out = new HashMap<>();
        for (ItemStack stack : player.getInventory().getStorageContents()) {
            if (stack != null && !stack.getType().isAir() && OrderMatch.deliverable(stack, module.settings())) {
                out.merge(OrderMatch.key(stack), stack.getAmount(), Integer::sum);
            }
        }
        return out;
    }

    /** Similar stacks combined up to their stack size, so 64 cobblestone from four slots is one mailbox row. */
    static List<ItemStack> merge(List<ItemStack> parts) {
        List<ItemStack> out = new ArrayList<>();
        for (ItemStack part : parts) {
            int left = part.getAmount();
            for (ItemStack into : out) {
                if (left == 0) {
                    break;
                }
                if (into.isSimilar(part) && into.getAmount() < into.getMaxStackSize()) {
                    int move = Math.min(left, into.getMaxStackSize() - into.getAmount());
                    into.setAmount(into.getAmount() + move);
                    left -= move;
                }
            }
            while (left > 0) {
                ItemStack fresh = part.clone();
                int size = Math.min(left, part.getMaxStackSize());
                fresh.setAmount(size);
                out.add(fresh);
                left -= size;
            }
        }
        return out;
    }

    private void giveBack(Player player, List<ItemStack> stacks) {
        for (ItemStack stack : stacks) {
            module.returnItem(player, stack);
        }
    }

    // --- cancelling and expiry ---

    void cancel(Player player, long id) {
        if (!module.available()) {
            plugin.messages().send(player, "ah-unavailable");
            return;
        }
        if (!economy().ready()) {
            plugin.messages().send(player, "economy-not-ready");
            return;
        }
        if (!locks.acquire(player.getUniqueId())) {
            plugin.messages().send(player, "ah-busy");
            return;
        }
        repository.cancel(id, player.getUniqueId(), economy()).whenComplete((refund, error) -> {
            locks.release(player.getUniqueId());
            if (error != null) {
                unavailable(player, "cancel " + id, error);
                return;
            }
            if (refund == null) {
                plugin.messages().send(player, "order-cancel-missing", Messages.placeholder("id", String.valueOf(id)));
                return;
            }
            economy().refresh(player.getUniqueId());
            plugin.getLogger().info("Buy order cancelled: order=" + id + " refund=" + refund.toPlainString());
            plugin.messages().send(player, "order-cancelled",
                    Messages.placeholder("id", String.valueOf(id)),
                    Messages.placeholder("amount", economy().format(refund)));
        });
    }

    /** One sweeper step: expire and refund due orders, then delete those ended past the keep window. */
    CompletableFuture<Void> sweep(int batch) {
        if (!economy().ready()) {
            return CompletableFuture.completedFuture(null);
        }
        return repository.expireDue(batch, economy()).thenCompose(ended -> {
            if (!ended.isEmpty()) {
                plugin.getLogger().info("Buy orders: expired " + ended.size() + " order(s) and refunded their buyers.");
                economy().refresh(ended.stream().map(OrderRepository.Ended::buyer).distinct().toArray(UUID[]::new));
                for (OrderRepository.Ended order : ended) {
                    Player buyer = plugin.getServer().getPlayer(order.buyer());
                    if (buyer != null) {
                        plugin.messages().send(buyer, "order-expired",
                                Messages.placeholder("id", String.valueOf(order.id())),
                                Messages.placeholder("item", AuctionMenu.pretty(order.itemType())),
                                Messages.placeholder("amount", economy().format(order.refunded())));
                    }
                }
            }
            return settings.keepDays() > 0
                    ? repository.purgeEnded(settings.keepDays(), batch)
                    : CompletableFuture.completedFuture(0);
        }).thenAccept(purged -> {
            if (purged > 0) {
                plugin.getLogger().info("Buy orders: deleted " + purged + " order(s) that ended over "
                        + settings.keepDays() + " days ago.");
            }
        });
    }

    // --- menus ---

    void openMenu(Player player) {
        new OrdersMenu(plugin, module, this, player, false).open();
    }

    void openMine(Player player) {
        new OrdersMenu(plugin, module, this, player, true).open();
    }

    // --- helpers ---

    private boolean refused(Player player) {
        if (!module.available()) {
            plugin.messages().send(player, "ah-unavailable");
            return true;
        }
        if (!economy().ready()) {
            plugin.messages().send(player, "economy-not-ready");
            return true;
        }
        if (!plugin.canTrade(player)) {
            plugin.messages().send(player, "order-in-combat");
            return true;
        }
        return false;
    }

    private void unavailable(Player player, String what, Throwable error) {
        plugin.messages().send(player, "ah-unavailable");
        plugin.getLogger().warning("Buy order " + what + " failed: " + error.getMessage());
    }
}
