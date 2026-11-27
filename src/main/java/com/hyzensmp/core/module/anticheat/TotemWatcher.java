package com.hyzensmp.core.module.anticheat;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import io.papermc.paper.datacomponent.DataComponentTypes;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityResurrectEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** Times how long after a totem pops a new one reaches the offhand: passively for S1b, on demand for /totempop. */
final class TotemWatcher implements Listener {

    static final String CHECK = "AutoTotem";
    private static final double LETHAL = 1.0E6;
    private static final int PING_PERIOD_TICKS = 40;
    private static final int PING_SAMPLES = 60;

    record Settings(boolean enabled, long thresholdMs, boolean compensatePing, int watchTicks, int testTicks) {

        static Settings from(ConfigurationSection section) {
            ConfigurationSection auto = section == null ? null : section.getConfigurationSection("auto-totem");
            ConfigurationSection test = section == null ? null : section.getConfigurationSection("totempop");
            return new Settings(
                    auto == null || auto.getBoolean("enabled", true),
                    Math.max(0, auto == null ? 150 : auto.getLong("threshold-ms", 150)),
                    auto == null || auto.getBoolean("compensate-ping", true),
                    Math.max(1, auto == null ? 40 : auto.getInt("watch-ticks", 40)),
                    Math.max(1, (test == null ? 5 : test.getInt("window-seconds", 5)) * 20));
        }
    }

    record Timing(int ticks, long millis, int ping, String method) {

        long adjusted(boolean compensate) {
            return compensate ? Math.max(0, millis - ping) : millis;
        }

        String describe() {
            return ticks + (ticks == 1 ? " tick" : " ticks") + " (" + millis + " ms, ping " + ping + " ms) via " + method;
        }
    }

    private static final class Test {
        final CommandSender staff;
        boolean resurrected;
        boolean offhandKept;
        boolean saved;
        ItemStack popped;

        Test(CommandSender staff) {
            this.staff = staff;
        }
    }

    private static final class Watch {
        final UUID uuid;
        final String name;
        final int popTick;
        final long popNanos;
        final int windowTicks;
        final Test test;
        volatile String method = "unknown";
        volatile int actionTick = Integer.MIN_VALUE;
        volatile long actionNanos;
        volatile boolean done;

        Watch(Player player, int windowTicks, Test test) {
            this.uuid = player.getUniqueId();
            this.name = player.getName();
            this.popTick = Bukkit.getCurrentTick();
            this.popNanos = System.nanoTime();
            this.windowTicks = windowTicks;
            this.test = test;
        }

        void act(String how) {
            method = how;
            actionTick = Bukkit.getCurrentTick();
            actionNanos = System.nanoTime();
        }
    }

    private record Snapshot(double health, double absorption, int fireTicks, Collection<PotionEffect> effects) {

        static Snapshot of(Player player) {
            return new Snapshot(player.getHealth(), player.getAbsorptionAmount(), player.getFireTicks(),
                    List.copyOf(player.getActivePotionEffects()));
        }

        void restore(Player player) {
            for (PotionEffect effect : player.getActivePotionEffects()) {
                player.removePotionEffect(effect.getType());
            }
            player.addPotionEffects(effects);
            player.setAbsorptionAmount(absorption);
            AttributeInstance max = player.getAttribute(Attribute.MAX_HEALTH);
            player.setHealth(Math.max(1, Math.min(health, max == null ? 20 : max.getValue())));
            player.setFireTicks(fireTicks);
        }
    }

    private final HyzenCore plugin;
    private final AnticheatModule module;
    private final Settings settings;
    private final Map<UUID, Test> armed = new ConcurrentHashMap<>();
    private final Map<UUID, Watch> watches = new ConcurrentHashMap<>();
    private final Map<UUID, List<ItemStack>> owed = new ConcurrentHashMap<>();
    private final Map<UUID, Deque<Integer>> pings = new ConcurrentHashMap<>();

    TotemWatcher(HyzenCore plugin, AnticheatModule module, Settings settings) {
        this.plugin = plugin;
        this.module = module;
        this.settings = settings;
    }

    Settings settings() {
        return settings;
    }

    void start() {
        Schedulers.globalTimer(plugin, this::samplePings, PING_PERIOD_TICKS, PING_PERIOD_TICKS);
    }

    private void samplePings() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            int ping = player.getPing();
            // 0 is the placeholder before the first keep-alive answer, not a measurement.
            if (ping <= 0) {
                continue;
            }
            Deque<Integer> samples = pings.computeIfAbsent(player.getUniqueId(), key -> new ArrayDeque<>());
            synchronized (samples) {
                samples.addLast(ping);
                while (samples.size() > PING_SAMPLES) {
                    samples.removeFirst();
                }
            }
        }
    }

    /** The lowest ping of the last two minutes: Paper's running average stays high for seconds after a lag spike. */
    private int ping(Player player) {
        int ping = Math.max(0, player.getPing());
        Deque<Integer> samples = pings.get(player.getUniqueId());
        if (samples != null) {
            synchronized (samples) {
                for (int sample : samples) {
                    ping = Math.min(ping, sample);
                }
            }
        }
        return ping;
    }

    /** Vanilla resurrects from any item with this component, not only the totem. */
    static boolean isTotem(ItemStack item) {
        return item != null && !item.isEmpty() && item.hasData(DataComponentTypes.DEATH_PROTECTION);
    }

    // --- /totempop ---

    /** Runs on the target's thread. */
    void test(CommandSender staff, Player target) {
        Messages messages = plugin.messages();
        var name = Messages.placeholder("player", target.getName());
        GameMode mode = target.getGameMode();
        if (mode == GameMode.CREATIVE || mode == GameMode.SPECTATOR) {
            messages.send(staff, "totempop-gamemode", name);
            return;
        }
        if (target.isDead() || target.isInvulnerable()) {
            messages.send(staff, "totempop-unavailable", name);
            return;
        }
        PlayerInventory inventory = target.getInventory();
        if (!isTotem(inventory.getItemInMainHand()) && !isTotem(inventory.getItemInOffHand())) {
            messages.send(staff, "totempop-no-totem", name);
            return;
        }
        Watch running = watches.get(target.getUniqueId());
        if (armed.containsKey(target.getUniqueId()) || (running != null && running.test != null)) {
            messages.send(staff, "totempop-busy", name);
            return;
        }

        Snapshot before = Snapshot.of(target);
        Test test = new Test(staff);
        armed.put(target.getUniqueId(), test);
        try {
            target.damage(LETHAL, DamageSource.builder(DamageType.GENERIC).build());
        } finally {
            armed.remove(target.getUniqueId());
        }
        if (target.isDead()) {
            plugin.getLogger().severe("Anticheat: /totempop by " + staff.getName() + " killed " + target.getName()
                    + " despite the resurrection guard.");
            messages.send(staff, "internal-error");
            return;
        }
        before.restore(target);
        if (!test.resurrected) {
            messages.send(staff, "totempop-blocked", name);
            return;
        }
        plugin.getLogger().info("Anticheat: " + staff.getName() + " popped " + target.getName() + "'s totem with /totempop.");
        if (test.offhandKept) {
            refund(target, test.popped, false);
            messages.send(staff, "totempop-offhand-kept", name);
            return;
        }
        messages.send(staff, "totempop-started", name,
                Messages.placeholder("seconds", String.valueOf(settings.testTicks() / 20)));
    }

    // --- detection ---

    @EventHandler(priority = EventPriority.MONITOR)
    public void onResurrect(EntityResurrectEvent event) {
        if (!(event.getEntity() instanceof Player player)) {
            return;
        }
        Test test = armed.get(player.getUniqueId());
        if (event.isCancelled()) {
            if (test == null) {
                saveWithHeldTotem(event, player);
                return;
            }
            // A staff test must never be what kills someone, whoever cancelled the resurrection.
            event.setCancelled(false);
            plugin.getLogger().warning("Anticheat: un-cancelled " + player.getName() + "'s resurrection during /totempop.");
        }
        EquipmentSlot hand = event.getHand();
        PlayerInventory inventory = player.getInventory();
        ItemStack used = hand == null ? null : inventory.getItem(hand);
        ItemStack offhand = inventory.getItemInOffHand();
        boolean offhandKept = hand == EquipmentSlot.OFF_HAND ? isTotem(offhand) && offhand.getAmount() > 1 : isTotem(offhand);
        if (test != null) {
            test.resurrected = true;
            test.offhandKept = offhandKept;
            test.popped = used == null || used.isEmpty() ? null : used.asOne();
        }
        if (offhandKept || (test == null && !settings.enabled())) {
            return;
        }
        Watch watch = new Watch(player, test == null ? settings.watchTicks() : settings.testTicks(), test);
        Watch previous = watches.put(player.getUniqueId(), watch);
        if (previous != null) {
            close(previous, player, null);
        }
        Schedulers.entityLater(plugin, player, () -> poll(watch, player), () -> close(watch, null, null), 1);
    }

    /** A lethal hit while /totempop holds their totem meets that totem, as it would have without the test. */
    private void saveWithHeldTotem(EntityResurrectEvent event, Player player) {
        Watch watch = watches.get(player.getUniqueId());
        if (watch == null || watch.done || watch.test == null || watch.test.popped == null) {
            return;
        }
        watch.test.popped = null;
        watch.test.saved = true;
        event.setCancelled(false);
        player.clearActivePotionEffects();
        player.addPotionEffects(List.of(
                new PotionEffect(PotionEffectType.REGENERATION, 900, 1),
                new PotionEffect(PotionEffectType.ABSORPTION, 100, 1),
                new PotionEffect(PotionEffectType.FIRE_RESISTANCE, 800, 0)));
        plugin.getLogger().info("Anticheat: " + player.getName() + " took a lethal hit during /totempop; the held totem saved them.");
        plugin.messages().send(watch.test.staff, "totempop-saved", Messages.placeholder("player", player.getName()));
        close(watch, player, null);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        Watch watch = watches.get(player.getUniqueId());
        if (watch == null) {
            return;
        }
        String how = switch (event.getClick()) {
            case SWAP_OFFHAND -> "offhand key";
            case NUMBER_KEY -> "hotbar key " + (event.getHotbarButton() + 1);
            case SHIFT_LEFT, SHIFT_RIGHT -> "shift-click";
            default -> "click";
        };
        watch.act(how + where(event.getView().getTopInventory().getType()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player && watches.get(player.getUniqueId()) instanceof Watch watch) {
            watch.act("drag" + where(event.getView().getTopInventory().getType()));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSwap(PlayerSwapHandItemsEvent event) {
        Watch watch = watches.get(event.getPlayer().getUniqueId());
        if (watch != null && isTotem(event.getOffHandItem())) {
            watch.act("swap-hands key");
        }
    }

    private static String where(InventoryType top) {
        return top == InventoryType.CRAFTING ? ", no container open" : ", " + top.name().toLowerCase() + " open";
    }

    private void poll(Watch watch, Player player) {
        if (watch.done) {
            return;
        }
        int now = Bukkit.getCurrentTick();
        if (isTotem(player.getInventory().getItemInOffHand())) {
            boolean acted = watch.actionTick >= watch.popTick;
            int tick = acted ? watch.actionTick : now;
            long nanos = acted ? watch.actionNanos : System.nanoTime();
            close(watch, player, new Timing(tick - watch.popTick, Math.max(0, (nanos - watch.popNanos) / 1_000_000L),
                    ping(player), acted ? watch.method : "unknown"));
            return;
        }
        if (now - watch.popTick >= watch.windowTicks || player.isDead()) {
            close(watch, player, null);
            return;
        }
        Schedulers.entityLater(plugin, player, () -> poll(watch, player), () -> close(watch, null, null), 1);
    }

    /** Ends a watch exactly once. {@code player} is null when they are gone; {@code timing} null means no re-equip. */
    private void close(Watch watch, Player player, Timing timing) {
        if (watch.done) {
            return;
        }
        watch.done = true;
        watches.remove(watch.uuid, watch);
        boolean fast = timing != null && timing.adjusted(settings.compensatePing()) < settings.thresholdMs();
        if (fast) {
            module.flagAutoTotem(watch.uuid, watch.name, timing,
                    watch.test == null ? null : watch.test.staff.getName());
        }
        if (watch.test == null) {
            return;
        }
        Messages messages = plugin.messages();
        CommandSender staff = watch.test.staff;
        var name = Messages.placeholder("player", watch.name);
        if (watch.test.saved) {
            return;
        }
        if (player == null) {
            messages.send(staff, "totempop-left", name);
        } else if (timing == null) {
            messages.send(staff, "totempop-none", name,
                    Messages.placeholder("seconds", String.valueOf(watch.windowTicks / 20)));
        } else {
            messages.send(staff, "totempop-result", name,
                    Messages.placeholder("ticks", String.valueOf(timing.ticks())),
                    Messages.placeholder("ms", String.valueOf(timing.millis())),
                    Messages.placeholder("ping", String.valueOf(timing.ping())),
                    Messages.placeholder("method", timing.method()));
            messages.send(staff, fast ? "totempop-flagged" : "totempop-human",
                    Messages.placeholder("threshold", String.valueOf(settings.thresholdMs())));
        }
        // Inventory only when a new watch has started: a refund into the offhand would read as a re-equip.
        boolean replaced = watches.get(watch.uuid) != null;
        if (player == null) {
            owe(watch.uuid, watch.test.popped);
        } else {
            refund(player, watch.test.popped, !replaced);
        }
    }

    // --- refunds ---

    private void refund(Player player, ItemStack item, boolean offhand) {
        if (item == null) {
            return;
        }
        if (player.isDead()) {
            owe(player.getUniqueId(), item);
            return;
        }
        PlayerInventory inventory = player.getInventory();
        if (offhand && inventory.getItemInOffHand().isEmpty()) {
            inventory.setItemInOffHand(item);
            return;
        }
        for (ItemStack left : inventory.addItem(item).values()) {
            player.getWorld().dropItem(player.getLocation(), left);
        }
    }

    private void owe(UUID uuid, ItemStack item) {
        if (item != null) {
            owed.computeIfAbsent(uuid, key -> new CopyOnWriteArrayList<>()).add(item);
        }
    }

    private void payOwed(Player player) {
        Schedulers.entityLater(plugin, player, () -> {
            if (player.isDead() || !owed.containsKey(player.getUniqueId())) {
                return;
            }
            List<ItemStack> items = owed.remove(player.getUniqueId());
            if (items != null) {
                items.forEach(item -> refund(player, item, false));
            }
        }, () -> { }, 1);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        pings.remove(player.getUniqueId());
        Watch watch = watches.get(player.getUniqueId());
        if (watch == null) {
            return;
        }
        if (watch.test != null && !player.isDead()) {
            ItemStack popped = watch.test.popped;
            watch.test.popped = null;
            close(watch, null, null);
            refund(player, popped, false);
            return;
        }
        close(watch, null, null);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        payOwed(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        payOwed(event.getPlayer());
    }

    /** Ends every running test so nobody is left a totem short by a restart. Owed refunds are lost then, and logged. */
    void shutdown() {
        for (Watch watch : List.copyOf(watches.values())) {
            Player player = Bukkit.getPlayer(watch.uuid);
            if (watch.test != null && player != null && !player.isDead()) {
                ItemStack popped = watch.test.popped;
                watch.test.popped = null;
                close(watch, null, null);
                refund(player, popped, true);
            } else {
                close(watch, null, null);
            }
        }
        owed.forEach((uuid, items) -> plugin.getLogger().warning("Anticheat: " + items.size()
                + " /totempop refund(s) for " + uuid + " were not delivered before shutdown."));
        owed.clear();
    }
}
