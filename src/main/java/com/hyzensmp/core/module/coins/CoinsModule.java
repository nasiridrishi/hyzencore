package com.hyzensmp.core.module.coins;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.module.coins.CoinSettings.ShopEntry;
import com.hyzensmp.core.module.coins.CoinStore.Action;
import com.hyzensmp.core.module.leaderboards.LeaderboardsModule;
import com.hyzensmp.core.module.shop.ShopModule;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/** Hyzen Coins: a second currency in whole coins, earned by playing and spent in /hcshop, never sold. */
public final class CoinsModule implements Module {

    static final String ADMIN_PERMISSION = "hyzen.coins.admin";

    private HyzenCore plugin;
    private CoinStore store;
    private Earnings earnings;
    private CoinShopMenu menu;
    private final Map<UUID, Long> balances = new ConcurrentHashMap<>();
    private volatile boolean ready;
    private volatile boolean started;
    private volatile FileConfiguration loadedFrom;
    private volatile CoinSettings settings;
    private Runnable unregisterPlaceholders = () -> { };

    @Override
    public String id() {
        return "coins";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        this.menu = new CoinShopMenu(plugin, this);
        new HcCommand(plugin, this).register("hc");
        new HcShopCommand(plugin, this).register("hcshop");
        if (plugin.database() == null) {
            plugin.getLogger().warning("Coins need storage.type: postgres; /hc and /hcshop are off.");
            return;
        }
        this.store = new CoinStore(plugin.database());
        this.earnings = new Earnings(plugin, this);
        CoinSettings loaded = settings();
        Schedulers.async(plugin, () -> {
            try {
                balances.putAll(store.loadAll());
                ready = true;
                Schedulers.global(plugin, () -> {
                    earnings.start();
                    started = true;
                });
                plugin.getLogger().info("Coins ready: " + balances.size() + " balance(s) loaded. 1 coin per "
                        + Earnings.duration((long) loaded.seconds(CoinSettings.Tier.AFK)) + " AFK, down to "
                        + Earnings.duration((long) loaded.seconds(CoinSettings.Tier.FIGHTING)) + " fighting, "
                        + loaded.shop().size() + " /hcshop item(s).");
            } catch (SQLException failed) {
                plugin.getLogger().severe("Coins: could not load balances, so coins stay off until a restart: " + failed.getMessage());
            }
        });
        if (plugin.getServer().getPluginManager().getPlugin("PlaceholderAPI") != null) {
            this.unregisterPlaceholders = CoinsExpansion.register(plugin, this);
        }
    }

    @Override
    public void onDisable(HyzenCore plugin) {
        unregisterPlaceholders.run();
        if (started) {
            earnings.stop();
        }
    }

    Earnings earnings() {
        return earnings;
    }

    boolean active() {
        return store != null;
    }

    /** Whether every balance is resident; nothing reads or moves coins before this. */
    public boolean ready() {
        return ready;
    }

    /** Re-read after /hyzencore reload, which swaps the config object rather than notifying modules. */
    CoinSettings settings() {
        FileConfiguration config = plugin.getConfig();
        if (config != loadedFrom) {
            synchronized (this) {
                if (config != loadedFrom) {
                    Predicate<Material> sellable = plugin.modules().get("shop") instanceof ShopModule shop
                            ? shop::sellable : material -> false;
                    settings = CoinSettings.load(config, plugin.getLogger(), sellable);
                    loadedFrom = config;
                }
            }
        }
        return settings;
    }

    CoinStore store() {
        return store;
    }

    public long balance(UUID player) {
        return balances.getOrDefault(player, 0L);
    }

    /** e.g. {@code 1,250 HC}. Display only. */
    public String format(long coins) {
        return String.format(Locale.US, "%,d", coins) + " " + settings().symbol();
    }

    void cache(UUID player, long balance) {
        balances.put(player, balance);
    }

    /** Highest first, skipping players the leaderboards hide (staff). */
    List<Map.Entry<UUID, Long>> top(int n) {
        LeaderboardsModule boards = plugin.modules().get("leaderboards") instanceof LeaderboardsModule module ? module : null;
        List<Map.Entry<UUID, Long>> all = new ArrayList<>();
        for (Map.Entry<UUID, Long> entry : balances.entrySet()) {
            if (entry.getValue() > 0 && (boards == null || !boards.hidden(entry.getKey()))) {
                all.add(Map.entry(entry.getKey(), entry.getValue()));
            }
        }
        all.sort(Map.Entry.<UUID, Long>comparingByValue().reversed());
        return all.subList(0, Math.min(n, all.size()));
    }

    // --- /hcshop (HC3) ---

    void openShop(Player player) {
        if (!active()) {
            plugin.messages().send(player, "coins-unavailable");
        } else if (!ready) {
            plugin.messages().send(player, "coins-loading");
        } else {
            menu.open(player);
        }
    }

    /** Room is checked and the item handed over on the same tick as the debit, so nothing can fill the gap. */
    void buy(Player player, ShopEntry chosen) {
        if (!active() || !ready) {
            plugin.messages().send(player, active() ? "coins-loading" : "coins-unavailable");
            return;
        }
        ShopEntry entry = settings().entry(chosen.key());
        if (entry == null || !entry.equals(chosen)) {
            plugin.messages().send(player, "coins-shop-changed");
            return;
        }
        ItemStack stack = entry.stack();
        if (!fits(player.getInventory(), stack)) {
            plugin.messages().send(player, "coins-shop-no-room", Messages.placeholder("slots", String.valueOf(entry.stacks())));
            return;
        }
        UUID id = player.getUniqueId();
        CoinStore.Result result;
        try {
            result = store.buy(id, entry);
        } catch (SQLException failed) {
            plugin.getLogger().warning("Coins: " + player.getName() + " could not buy " + entry.key() + ": " + failed.getMessage());
            plugin.messages().send(player, "coins-unavailable");
            return;
        }
        String per = per(entry);
        switch (result.outcome()) {
            case INSUFFICIENT -> {
                cache(id, result.balance());
                plugin.messages().send(player, "coins-shop-insufficient",
                        Messages.placeholder("cost", format(entry.price())),
                        Messages.placeholder("balance", format(result.balance())));
            }
            case LIMIT -> plugin.messages().send(player, "coins-shop-limit",
                    Messages.placeholder("item", label(entry)),
                    Messages.placeholder("limit", String.valueOf(entry.limit())),
                    Messages.placeholder("per", per));
            case SOLD_OUT -> plugin.messages().send(player, "coins-shop-sold-out",
                    Messages.placeholder("item", label(entry)),
                    Messages.placeholder("per", per));
            case OK -> {
                cache(id, result.balance());
                Map<Integer, ItemStack> left = player.getInventory().addItem(stack);
                for (ItemStack extra : left.values()) {
                    plugin.getLogger().warning("Coins: " + player.getName() + "'s inventory changed mid-purchase; dropped " + extra + " at their feet.");
                    player.getWorld().dropItemNaturally(player.getLocation(), extra);
                }
                plugin.getLogger().info("Coins: " + player.getName() + " bought " + entry.key() + " for " + entry.price()
                        + " (now " + result.balance() + ")");
                plugin.messages().send(player, "coins-shop-bought",
                        Messages.placeholder("item", label(entry)),
                        Messages.placeholder("cost", format(entry.price())),
                        Messages.placeholder("balance", format(result.balance())));
            }
        }
    }

    /** Whether the backpack and hotbar can take every item of {@code stack}. */
    private static boolean fits(PlayerInventory inventory, ItemStack stack) {
        int max = stack.getMaxStackSize();
        int room = 0;
        for (ItemStack slot : inventory.getStorageContents()) {
            if (slot == null || slot.getType().isAir()) {
                room += max;
            } else if (slot.isSimilar(stack)) {
                room += Math.max(0, max - slot.getAmount());
            }
            if (room >= stack.getAmount()) {
                return true;
            }
        }
        return false;
    }

    /** " every 7 days", " every 12h", or "" for a cap that never resets. */
    static String per(ShopEntry entry) {
        int hours = entry.windowHours();
        if (hours == 0) {
            return "";
        }
        if (hours % 24 != 0) {
            return " every " + hours + "h";
        }
        return hours == 24 ? " every day" : " every " + hours / 24 + " days";
    }

    /** e.g. {@code 16x experience bottle}, or the configured name without its colours. */
    static String label(ShopEntry entry) {
        if (entry.name() != null) {
            return PlainTextComponentSerializer.plainText().serialize(MiniMessage.miniMessage().deserialize(entry.name()));
        }
        String name = entry.material().name().toLowerCase(Locale.ROOT).replace('_', ' ');
        return entry.amount() == 1 ? name : entry.amount() + "x " + name;
    }

    /** Blocking; staff commands only. */
    CoinStore.Result change(UUID player, Action action, long amount, String actor) throws SQLException {
        CoinStore.Result result = store.change(player, action, amount, actor);
        if (result.outcome() == CoinStore.Outcome.OK) {
            cache(player, result.balance());
            plugin.getLogger().info("Coins: " + actor + " " + action.name().toLowerCase(Locale.ROOT) + " " + amount
                    + " for " + player + " (" + (result.delta() >= 0 ? "+" : "") + result.delta() + ", now " + result.balance() + ")");
        }
        return result;
    }
}
