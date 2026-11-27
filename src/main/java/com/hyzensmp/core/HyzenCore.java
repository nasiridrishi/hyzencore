package com.hyzensmp.core;

import com.hyzensmp.core.command.CoreCommand;
import com.hyzensmp.core.module.ModuleManager;
import com.hyzensmp.core.module.anticheat.AnticheatModule;
import com.hyzensmp.core.module.arrival.ArrivalModule;
import com.hyzensmp.core.module.auction.AuctionModule;
import com.hyzensmp.core.module.bounty.BountyModule;
import com.hyzensmp.core.module.chat.ChatModule;
import com.hyzensmp.core.module.chatfilter.ChatFilterModule;
import com.hyzensmp.core.module.coins.CoinsModule;
import com.hyzensmp.core.module.combat.CombatModule;
import com.hyzensmp.core.module.crates.CratesModule;
import com.hyzensmp.core.module.economy.EconomyModule;
import com.hyzensmp.core.module.homes.HomesModule;
import com.hyzensmp.core.module.leaderboards.LeaderboardsModule;
import com.hyzensmp.core.module.messaging.MessagingModule;
import com.hyzensmp.core.module.moderation.ModerationModule;
import com.hyzensmp.core.module.protection.ProtectionModule;
import com.hyzensmp.core.module.rewards.RewardsModule;
import com.hyzensmp.core.module.monitor.MonitorModule;
import com.hyzensmp.core.module.scoreboard.ScoreboardModule;
import com.hyzensmp.core.module.shop.ShopModule;
import com.hyzensmp.core.module.social.ClanModule;
import com.hyzensmp.core.module.social.FriendsModule;
import com.hyzensmp.core.module.social.PartyModule;
import com.hyzensmp.core.module.staff.StaffModule;
import com.hyzensmp.core.module.welcome.WelcomeModule;
import com.hyzensmp.core.module.tpa.TpaModule;
import com.hyzensmp.core.storage.Database;
import com.hyzensmp.core.storage.DatabaseSettings;
import com.hyzensmp.core.storage.FileStorage;
import com.hyzensmp.core.storage.PostgresDatabase;
import com.hyzensmp.core.storage.PostgresStorage;
import com.hyzensmp.core.storage.Storage;
import com.hyzensmp.core.util.Cooldowns;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.module.settings.SettingsModule;
import com.hyzensmp.core.settings.PlayerSettings;
import com.hyzensmp.core.world.VoidBiomeProvider;
import com.hyzensmp.core.world.VoidChunkGenerator;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.block.Biome;
import org.bukkit.entity.Player;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.plugin.java.JavaPlugin;
import org.jspecify.annotations.NonNull;

import java.util.function.Predicate;

/**
 * Hyzen SMP's gameplay core: one plugin of independently toggleable modules, replacing the monolith
 * plugins that fought each other over command aliases. Code stays scheduler-safe (region/async/entity
 * schedulers only), so it runs unchanged on Paper or Folia.
 */
public final class HyzenCore extends JavaPlugin {

    private Messages messages;
    private Cooldowns cooldowns;
    private Storage storage;
    private PostgresDatabase database;
    private ModuleManager modules;
    private PlayerSettings settings;

    // Shared combat gate. Defaults to "always allowed"; the combat-tag module replaces it so every
    // restricted action respects the tag through one method call rather than cross-plugin events.
    private volatile Predicate<Player> combatGuard = player -> true;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        this.messages = new Messages(this);
        this.messages.reload();
        this.cooldowns = new Cooldowns(this);
        getServer().getPluginManager().registerEvents(cooldowns, this);

        if (!openStorage()) {
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        this.settings = new PlayerSettings(this, database);
        getServer().getPluginManager().registerEvents(settings, this);
        this.modules = new ModuleManager(this);

        new CoreCommand(this).register("hyzencore");
        new com.hyzensmp.core.dev.DbBenchCommand(this).register("dbtest");

        registerModules();

        getLogger().info("HyzenCore enabled on " + getServer().getName() + ". Active modules: " + modules.enabledIds());
    }

    /**
     * Open the configured backend. Returns false if it could not be opened, which disables the
     * plugin: running on a silently-empty store would hand every player a fresh balance.
     */
    private boolean openStorage() {
        String type = getConfig().getString("storage.type", "file").trim().toLowerCase();
        if (!type.equals("postgres")) {
            this.storage = new FileStorage(this);
            return true;
        }
        try {
            this.database = new PostgresDatabase(this, DatabaseSettings.from(getConfig().getConfigurationSection("storage.postgres")));
            PostgresStorage postgres = new PostgresStorage(this, database);
            postgres.importFromFiles();
            this.storage = postgres;
            getLogger().info("Storage backend: PostgreSQL.");
            return true;
        } catch (Exception failed) {
            getLogger().severe("Could not open the PostgreSQL backend: " + failed.getMessage());
            return false;
        }
    }

    /** Register gameplay modules in priority order. Populated as each module lands. */
    private void registerModules() {
        modules.register(new HomesModule(this));
        modules.register(new TpaModule(this));
        modules.register(new ChatModule());
        modules.register(new EconomyModule());
        modules.register(new CombatModule());
        // After combat: the two share the damage event and are best read together.
        modules.register(new ArrivalModule());
        modules.register(new ShopModule());
        modules.register(new WelcomeModule());
        modules.register(new MessagingModule());
        modules.register(new SettingsModule());
        // After economy: both read the economy service at enable time.
        modules.register(new ScoreboardModule());
        modules.register(new AuctionModule());
        modules.register(new StaffModule());
        // After combat: a ban kick tells the combat tag it is not a combat log.
        modules.register(new ModerationModule());
        modules.register(new ChatFilterModule());
        modules.register(new AnticheatModule());
        // After economy and staff: reads balances and vanish at enable time.
        modules.register(new LeaderboardsModule());
        modules.register(new ProtectionModule());
        // After economy and shop: rewards pays through one and listens to the other's sales.
        modules.register(new RewardsModule());
        // After shop, staff and leaderboards: reads /sell prices, vanish and the hidden list.
        modules.register(new CoinsModule());
        // After economy: holds and pays bounties through it.
        modules.register(new BountyModule());
        // After staff: staff chat registers its chat listener first and wins a tie at LOWEST.
        modules.register(new FriendsModule());
        modules.register(new PartyModule());
        modules.register(new ClanModule());
        // After economy and staff: sells keys through one and hides trails of the other's vanished.
        modules.register(new CratesModule());
        modules.register(new MonitorModule());
    }

    @Override
    public void onDisable() {
        if (modules != null) {
            modules.disableAll();
        }
        if (storage != null) {
            storage.close();
        }
        if (database != null) {
            database.close();
        }
    }

    /** Per-player preferences; on the file backend they work but are not kept across restarts. */
    public PlayerSettings settings() {
        return settings;
    }

    /** Relational access, or null on the file backend. Features needing it must check. */
    public Database database() {
        return database;
    }

    public Messages messages() {
        return messages;
    }

    public Cooldowns cooldowns() {
        return cooldowns;
    }

    public Storage storage() {
        return storage;
    }

    public ModuleManager modules() {
        return modules;
    }

    /** Whether {@code player} may currently be teleported. False while combat-tagged. */
    public boolean canTeleport(Player player) {
        return combatGuard.test(player);
    }

    /** Whether {@code player} may currently trade. Same gate, named for the other call site. */
    public boolean canTrade(Player player) {
        return combatGuard.test(player);
    }

    /** Install the combat gate (called by the combat-tag module). Null resets to always-allowed. */
    public void setCombatGuard(Predicate<Player> guard) {
        this.combatGuard = guard == null ? player -> true : guard;
    }

    /** Generator ids Bukkit can ask for, e.g. {@code /mv create hub normal --generator HyzenCore:void}. */
    private static final String VOID_ID = "void";

    @Override
    public ChunkGenerator getDefaultWorldGenerator(@NonNull String worldName, String id) {
        if (!VOID_ID.equalsIgnoreCase(id)) {
            if (id != null && !id.isEmpty()) {
                getLogger().warning("Unknown generator id '" + id + "' requested for world '"
                        + worldName + "'. Known ids: " + VOID_ID);
            }
            return null;
        }
        getLogger().info("Providing void generator for world '" + worldName + "'.");
        return new VoidChunkGenerator(voidBiome(), getConfig().getInt("world-generators.void.spawn-y", 64));
    }

    @Override
    public BiomeProvider getDefaultBiomeProvider(@NonNull String worldName, String id) {
        return VOID_ID.equalsIgnoreCase(id) ? new VoidBiomeProvider(voidBiome()) : null;
    }

    private Biome voidBiome() {
        String name = getConfig().getString("world-generators.void.biome", "the_void");
        NamespacedKey key = NamespacedKey.fromString(name.toLowerCase().contains(":")
                ? name.toLowerCase() : "minecraft:" + name.toLowerCase());
        Biome biome = key == null ? null : Registry.BIOME.get(key);
        if (biome == null) {
            getLogger().warning("Unknown biome '" + name + "' for the void generator; using the_void.");
            return Biome.THE_VOID;
        }
        return biome;
    }
}
