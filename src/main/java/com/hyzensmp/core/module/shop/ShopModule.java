package com.hyzensmp.core.module.shop;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.module.economy.EconomyModule;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.util.Messages;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.logging.Level;

/** Buy withdraws before giving and sell takes before paying, so a failed step never makes free money or items. */
public final class ShopModule implements Module {

    private HyzenCore plugin;
    private EconomyService economy;

    private final List<ShopCategory> categories = new ArrayList<>();
    private final List<ShopItem> items = new ArrayList<>();
    private final Map<Material, ShopItem> byMaterial = new LinkedHashMap<>();
    private ShopMenu menu;
    private SellLedger ledger;
    private SellWindows windows;
    private final List<BiConsumer<Player, BigDecimal>> saleListeners = new CopyOnWriteArrayList<>();

    @Override
    public String id() {
        return "shop";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        if (!(plugin.modules().get("economy") instanceof EconomyModule economyModule)) {
            plugin.getLogger().warning("Shop disabled: the economy module is not active.");
            return;
        }
        this.economy = economyModule.economy();

        String title = plugin.getConfig().getString("modules.shop.menu-title", "<dark_gray>Shop");
        loadCategories();
        this.menu = new ShopMenu(plugin, this, categories, economy, title);
        this.ledger = new SellLedger(plugin, plugin.database(), economy);
        this.windows = new SellWindows(plugin, this, economy,
                plugin.getConfig().getString("modules.shop.sell-title", "<dark_gray>Sell items"));
        plugin.getServer().getPluginManager().registerEvents(windows, plugin);
        if (!ledger.logged()) {
            plugin.getLogger().warning("Shop: sales are not logged without storage.type: postgres, and /sellhistory is off.");
        }

        new ShopCommand(plugin, this).register("shop");
        new SellCommand(plugin, this).register("sell");
        new SellAllCommand(plugin, this).register("sellall");
        new WorthCommand(plugin, this).register("worth");
        new SellHistoryCommand(plugin, this).register("sellhistory");
        plugin.getLogger().info("Shop loaded with " + items.size() + " items in " + categories.size() + " categories.");
    }

    @Override
    public void onDisable(HyzenCore plugin) {
        if (windows != null) {
            windows.closeAll();
        }
    }

    private void loadCategories() {
        ConfigurationSection section = plugin.getConfig().getConfigurationSection("modules.shop.categories");
        if (section == null) {
            plugin.getLogger().warning("Shop: no modules.shop.categories configured; the shop is empty.");
            return;
        }
        Set<Integer> usedSlots = new HashSet<>();
        for (String id : section.getKeys(false)) {
            ConfigurationSection category = section.getConfigurationSection(id);
            if (category == null) {
                continue;
            }
            Material icon = Material.matchMaterial(category.getString("icon", "CHEST"));
            int slot = category.getInt("slot", -1);
            if (icon == null || !icon.isItem() || slot < 0 || slot >= ShopMenu.HUB_SIZE || !usedSlots.add(slot)) {
                plugin.getLogger().warning("Shop: category '" + id + "' needs a valid icon and a free slot 0-"
                        + (ShopMenu.HUB_SIZE - 1) + "; skipping.");
                continue;
            }
            List<ShopItem> categoryItems = loadItems(id, category.getConfigurationSection("items"));
            if (categoryItems.isEmpty()) {
                plugin.getLogger().warning("Shop: category '" + id + "' has no valid items; skipping.");
                continue;
            }
            categories.add(new ShopCategory(id, category.getString("title", id), icon, slot, List.copyOf(categoryItems)));
        }
    }

    private List<ShopItem> loadItems(String categoryId, ConfigurationSection section) {
        List<ShopItem> loaded = new ArrayList<>();
        if (section == null) {
            return loaded;
        }
        for (String key : section.getKeys(false)) {
            Material material = Material.matchMaterial(key);
            if (material == null || !material.isItem()) {
                plugin.getLogger().warning("Shop: '" + key + "' in " + categoryId + " is not a valid item; skipping.");
                continue;
            }
            ConfigurationSection entry = section.getConfigurationSection(key);
            if (entry == null) {
                continue;
            }
            BigDecimal buy = entry.contains("buy") ? money(entry.getDouble("buy")) : null;
            BigDecimal sell = entry.contains("sell") ? money(entry.getDouble("sell")) : null;
            if (buy == null && sell == null) {
                plugin.getLogger().warning("Shop: '" + key + "' in " + categoryId + " has neither buy nor sell price; skipping.");
                continue;
            }
            int amount = Math.max(1, Math.min(material.getMaxStackSize(), entry.getInt("amount", 1)));
            ShopItem item = new ShopItem(material, buy, sell, amount);
            loaded.add(item);
            ShopItem existing = byMaterial.get(material);
            if (existing == null) {
                items.add(item);
                byMaterial.put(material, item);
            } else if (!Objects.equals(existing.buyPrice(), buy) || !Objects.equals(existing.sellPrice(), sell)) {
                // Buying in the GUI uses this row's price, but /sell and /sellall use the first one.
                plugin.getLogger().warning("Shop: '" + key + "' in " + categoryId
                        + " is priced differently from its first listing; /sell uses the first.");
            }
        }
        return loaded;
    }

    // --- GUI ---

    public void openMenu(Player player) {
        menu.openHub(player);
    }

    // --- buying ---

    /** Buy {@code amount} of an item at its unit price. Withdraws first; gives items only on success. */
    public void buy(Player player, ShopItem item, int amount) {
        if (notReady(player)) {
            return;
        }
        if (!item.canBuy()) {
            plugin.messages().send(player, "shop-not-buyable", Messages.placeholder("item", name(item.material())));
            return;
        }
        BigDecimal total = money(item.buyPrice().multiply(BigDecimal.valueOf(amount)));
        if (economy.withdraw(player.getUniqueId(), total) != EconomyService.Result.OK) {
            plugin.messages().send(player, "shop-buy-insufficient",
                    Messages.placeholder("cost", economy.format(total)),
                    Messages.placeholder("balance", economy.format(economy.balance(player.getUniqueId()))));
            return;
        }
        Map<Integer, ItemStack> leftover = player.getInventory().addItem(new ItemStack(item.material(), amount));
        if (!leftover.isEmpty() && player.getLocation().getWorld() != null) {
            for (ItemStack extra : leftover.values()) {
                player.getLocation().getWorld().dropItemNaturally(player.getLocation(), extra);
            }
            plugin.messages().send(player, "shop-inventory-full");
        }
        plugin.messages().send(player, "shop-bought",
                Messages.placeholder("count", String.valueOf(amount)),
                Messages.placeholder("item", name(item.material())),
                Messages.placeholder("cost", economy.format(total)));
    }

    // --- selling ---

    public void openSellWindow(Player player) {
        windows.open(player);
    }

    /** Sell the player's main-hand stack ({@code /sell hand}). */
    public void sellHeld(Player player) {
        if (notReady(player)) {
            return;
        }
        ItemStack hand = player.getInventory().getItemInMainHand();
        if (hand.getType().isAir()) {
            plugin.messages().send(player, "shop-sell-none");
            return;
        }
        BigDecimal price = sellPrice(hand.getType());
        if (price == null) {
            plugin.messages().send(player, "shop-not-sellable", Messages.placeholder("item", name(hand.getType())));
            return;
        }
        ItemStack sold = hand.clone();
        player.getInventory().setItemInMainHand(null);
        BigDecimal total = pay(player, List.of(new SellLedger.Line(sold.getType(), sold.getAmount(), price)),
                SellLedger.Source.HAND);
        if (total == null) {
            player.getInventory().setItemInMainHand(sold);
            plugin.messages().send(player, "economy-unavailable");
            return;
        }
        sendSold(player, sold.getType(), sold.getAmount(), total);
    }

    /** Sell up to {@code limit} of one material from the inventory (/shop right-click, /sellall &lt;item&gt;). */
    public void sellCount(Player player, Material material, int limit, SellLedger.Source source) {
        if (notReady(player)) {
            return;
        }
        BigDecimal price = sellPrice(material);
        if (price == null) {
            plugin.messages().send(player, "shop-not-sellable", Messages.placeholder("item", name(material)));
            return;
        }
        PlayerInventory inv = player.getInventory();
        ItemStack[] storage = inv.getStorageContents();
        Map<Integer, ItemStack> taken = new LinkedHashMap<>();
        int remaining = limit;
        int sold = 0;
        for (int i = 0; i < storage.length && remaining > 0; i++) {
            ItemStack stack = storage[i];
            if (stack == null || stack.getType() != material) {
                continue;
            }
            taken.put(i, stack.clone());
            int take = Math.min(stack.getAmount(), remaining);
            remaining -= take;
            sold += take;
            int left = stack.getAmount() - take;
            if (left <= 0) {
                inv.setItem(i, null);
            } else {
                stack.setAmount(left);
                inv.setItem(i, stack);
            }
        }
        if (sold == 0) {
            plugin.messages().send(player, "shop-sell-none");
            return;
        }
        BigDecimal total = pay(player, List.of(new SellLedger.Line(material, sold, price)), source);
        if (total == null) {
            taken.forEach(inv::setItem);
            plugin.messages().send(player, "economy-unavailable");
            return;
        }
        sendSold(player, material, sold, total);
    }

    /** Sell every sellable stack in the inventory (bare /sellall). */
    public void sellEverything(Player player) {
        if (notReady(player)) {
            return;
        }
        PlayerInventory inv = player.getInventory();
        ItemStack[] storage = inv.getStorageContents();
        Map<Integer, ItemStack> taken = new LinkedHashMap<>();
        Map<Material, Integer> counts = new LinkedHashMap<>();
        for (int i = 0; i < storage.length; i++) {
            ItemStack stack = storage[i];
            if (stack == null || sellPrice(stack.getType()) == null) {
                continue;
            }
            taken.put(i, stack.clone());
            counts.merge(stack.getType(), stack.getAmount(), Integer::sum);
            inv.setItem(i, null);
        }
        if (taken.isEmpty()) {
            plugin.messages().send(player, "shop-sell-none");
            return;
        }
        List<SellLedger.Line> lines = new ArrayList<>(counts.size());
        counts.forEach((material, count) -> lines.add(new SellLedger.Line(material, count, sellPrice(material))));
        BigDecimal total = pay(player, lines, SellLedger.Source.SELLALL);
        if (total == null) {
            taken.forEach(inv::setItem);
            plugin.messages().send(player, "economy-unavailable");
            return;
        }
        plugin.messages().send(player, "sellall-summary",
                Messages.placeholder("count", items(counts.values().stream().mapToInt(Integer::intValue).sum())),
                Messages.placeholder("total", economy.format(total)));
    }

    // Every sell path removes the items before paying, so a refused payment must put them back.
    private boolean notReady(Player player) {
        if (economy.ready()) {
            return false;
        }
        plugin.messages().send(player, "economy-not-ready");
        return true;
    }

    /** Pays and logs one sale of items the caller has already taken. Null if nothing was paid. */
    BigDecimal pay(Player player, List<SellLedger.Line> lines, SellLedger.Source source) {
        BigDecimal total = SellLedger.total(lines);
        if (ledger.pay(player.getUniqueId(), lines, source) != EconomyService.Result.OK) {
            return null;
        }
        for (BiConsumer<Player, BigDecimal> listener : saleListeners) {
            try {
                listener.accept(player, total);
            } catch (RuntimeException failed) {
                plugin.getLogger().log(Level.WARNING, "A sale listener failed for " + player.getName(), failed);
            }
        }
        return total;
    }

    /** Called on the seller's thread after a logged, paid sale to the server. */
    public void onSale(BiConsumer<Player, BigDecimal> listener) {
        saleListeners.add(listener);
    }

    public boolean sellable(Material material) {
        return sellPrice(material) != null;
    }

    public boolean salesLogged() {
        return ledger != null && ledger.logged();
    }

    private void sendSold(Player player, Material material, int amount, BigDecimal total) {
        plugin.messages().send(player, "shop-sold",
                Messages.placeholder("count", String.valueOf(amount)),
                Messages.placeholder("item", name(material)),
                Messages.placeholder("total", economy.format(total)));
    }

    // --- worth / history ---

    public void sendWorth(Player player, Material material, int held) {
        BigDecimal price = sellPrice(material);
        if (price == null) {
            plugin.messages().send(player, "shop-not-sellable", Messages.placeholder("item", name(material)));
            return;
        }
        int stackSize = material.getMaxStackSize();
        plugin.messages().send(player, held > 0 ? "worth-held" : "worth-item",
                Messages.placeholder("item", name(material)),
                Messages.placeholder("count", String.valueOf(held)),
                Messages.placeholder("total", economy.format(price.multiply(BigDecimal.valueOf(Math.max(1, held))))),
                Messages.placeholder("each", economy.format(price)),
                Messages.placeholder("stack", economy.format(price.multiply(BigDecimal.valueOf(stackSize)))),
                Messages.placeholder("size", String.valueOf(stackSize)));
    }

    public void openPriceTable(Player player) {
        new WorthMenu(plugin, this, economy, player, plugin.getConfig().getString("modules.shop.worth-title", "<dark_gray>Item prices"))
                .open();
    }

    public void openSellHistory(Player player) {
        if (!ledger.logged()) {
            plugin.messages().send(player, "sellhistory-unavailable");
            return;
        }
        new SellHistoryMenu(plugin, ledger, economy, player,
                plugin.getConfig().getString("modules.shop.history-title", "<dark_gray>Your sales")).open();
    }

    // --- lookups / helpers ---

    /** A sellable material by name (for /sellall &lt;item&gt; and tab-complete), or null. */
    public Material sellableMaterial(String name) {
        Material material = Material.matchMaterial(name);
        if (material == null) {
            return null;
        }
        return sellPrice(material) != null ? material : null;
    }

    public List<String> sellableNames() {
        List<String> names = new ArrayList<>();
        for (ShopItem item : sellableItems()) {
            names.add(item.material().name().toLowerCase());
        }
        return names;
    }

    /** Null if it cannot be sold. A zero price counts as unsellable, since a zero deposit is refused. */
    BigDecimal sellPrice(Material material) {
        ShopItem item = byMaterial.get(material);
        return item != null && item.canSell() && item.sellPrice().signum() > 0 ? item.sellPrice() : null;
    }

    List<ShopItem> sellableItems() {
        List<ShopItem> out = new ArrayList<>();
        for (ShopItem item : items) {
            if (sellPrice(item.material()) != null) {
                out.add(item);
            }
        }
        return out;
    }

    static String name(Material material) {
        return material.name().toLowerCase().replace('_', ' ');
    }

    static String title(Material material) {
        StringBuilder out = new StringBuilder();
        for (String word : name(material).split(" ")) {
            if (!word.isEmpty()) {
                out.append(out.isEmpty() ? "" : " ").append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
            }
        }
        return out.toString();
    }

    private static BigDecimal money(double value) {
        return BigDecimal.valueOf(value).setScale(EconomyService.SCALE, RoundingMode.HALF_UP);
    }

    private static BigDecimal money(BigDecimal value) {
        return value.setScale(EconomyService.SCALE, RoundingMode.HALF_UP);
    }

    static String items(int count) {
        return count + (count == 1 ? " item" : " items");
    }
}
