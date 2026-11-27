package com.hyzensmp.core.module.homes;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.permissions.PermissionAttachmentInfo;

import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Per-player homes with a per-rank limit read from LuckPerms permission nodes ({@code hyzen.homes.N}).
 *
 * <p>Data safety: a player's homes are loaded asynchronously on join and cached. Mutations are
 * refused until that load completes ({@link #isLoaded}), so a command issued in the first tick after
 * join can never persist an empty set over the player's real homes on disk. This is the exact
 * data-loss failure mode that ruled out forcing EssentialsX onto Folia.
 */
public final class HomesModule implements Module, Listener {

    public static final String NAMESPACE = "homes";
    private static final String SECTION = "homes";
    private static final Pattern VALID_NAME = Pattern.compile("[a-z0-9_]{1,32}");
    private static final String PERMISSION_PREFIX = "hyzen.homes.";

    private final HyzenCore plugin;
    private final Map<UUID, Map<String, Location>> cache = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> loaded = new ConcurrentHashMap<>();
    private int defaultLimit = 1;
    private Set<String> blockedWorlds = Set.of();

    public HomesModule(HyzenCore plugin) {
        this.plugin = plugin;
    }

    @Override
    public String id() {
        return "homes";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.defaultLimit = Math.max(0, plugin.getConfig().getInt("modules.homes.default-limit", 1));
        this.blockedWorlds = plugin.getConfig().getStringList("modules.homes.blocked-worlds").stream()
                .map(w -> w.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());

        plugin.getServer().getPluginManager().registerEvents(this, plugin);

        new SetHomeCommand(plugin, this).register("sethome");
        new HomeCommand(plugin, this).register("home");
        new DelHomeCommand(plugin, this).register("delhome");
        new HomesListCommand(plugin, this).register("homes");

        // Cover players already online across a /reload or a late module enable.
        for (Player online : plugin.getServer().getOnlinePlayers()) {
            load(online.getUniqueId());
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        load(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        // Persistence already happened on each mutation; just release memory.
        cache.remove(uuid);
        loaded.remove(uuid);
    }

    private void load(UUID uuid) {
        loaded.put(uuid, Boolean.FALSE);
        plugin.storage().load(NAMESPACE, uuid.toString()).thenAccept(config -> {
            Map<String, Location> homes = new ConcurrentHashMap<>();
            ConfigurationSection section = config.getConfigurationSection(SECTION);
            if (section != null) {
                for (String name : section.getKeys(false)) {
                    Location location = section.getLocation(name);
                    if (location != null) {
                        homes.put(name, location);
                    }
                }
            }
            cache.put(uuid, homes);
            loaded.put(uuid, Boolean.TRUE);
        }).exceptionally(error -> {
            plugin.getLogger().warning("Could not load homes for " + uuid + ": " + error.getMessage());
            // Leave loaded=false so mutations stay blocked rather than risk overwriting good data.
            return null;
        });
    }

    private void persist(UUID uuid, Map<String, Location> homes) {
        YamlConfiguration config = new YamlConfiguration();
        for (Map.Entry<String, Location> entry : homes.entrySet()) {
            config.set(SECTION + "." + entry.getKey(), entry.getValue());
        }
        plugin.storage().save(NAMESPACE, uuid.toString(), config).exceptionally(error -> {
            plugin.getLogger().warning("Could not save homes for " + uuid + ": " + error.getMessage());
            return null;
        });
    }

    // --- API used by the command classes ---

    public boolean isLoaded(Player player) {
        return Boolean.TRUE.equals(loaded.get(player.getUniqueId()));
    }

    /** Read-only snapshot of a player's homes, name-sorted. */
    public Map<String, Location> homes(Player player) {
        Map<String, Location> homes = cache.get(player.getUniqueId());
        if (homes == null) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new TreeMap<>(homes));
    }

    public Location home(Player player, String name) {
        Map<String, Location> homes = cache.get(player.getUniqueId());
        return homes == null ? null : homes.get(name);
    }

    /** Result of a set attempt, so the command can pick the right message. */
    public enum SetResult { OK, LIMIT_REACHED, INVALID_NAME }

    public SetResult setHome(Player player, String name, Location location) {
        if (!isValidName(name)) {
            return SetResult.INVALID_NAME;
        }
        Map<String, Location> homes = cache.computeIfAbsent(player.getUniqueId(), k -> new ConcurrentHashMap<>());
        boolean replacing = homes.containsKey(name);
        if (!replacing && homes.size() >= limit(player)) {
            return SetResult.LIMIT_REACHED;
        }
        homes.put(name, location.clone());
        persist(player.getUniqueId(), homes);
        return SetResult.OK;
    }

    public boolean deleteHome(Player player, String name) {
        Map<String, Location> homes = cache.get(player.getUniqueId());
        if (homes == null || homes.remove(name) == null) {
            return false;
        }
        persist(player.getUniqueId(), homes);
        return true;
    }

    /** Highest home limit granted by permission, or the configured default. */
    public int limit(Player player) {
        if (player.hasPermission(PERMISSION_PREFIX + "unlimited")) {
            return Integer.MAX_VALUE;
        }
        int max = defaultLimit;
        for (PermissionAttachmentInfo info : player.getEffectivePermissions()) {
            if (!info.getValue()) {
                continue;
            }
            String perm = info.getPermission();
            if (perm.startsWith(PERMISSION_PREFIX)) {
                try {
                    max = Math.max(max, Integer.parseInt(perm.substring(PERMISSION_PREFIX.length())));
                } catch (NumberFormatException ignored) {
                    // non-numeric suffix such as "unlimited" — already handled above
                }
            }
        }
        return max;
    }

    public static String normalize(String raw) {
        return raw.toLowerCase(Locale.ROOT);
    }

    public static boolean isValidName(String name) {
        return VALID_NAME.matcher(name).matches();
    }

    /** Whether homes may be set in this world. Hub worlds are excluded so a slot is not wasted there. */
    public boolean allowsHomes(World world) {
        return world != null && !blockedWorlds.contains(world.getName().toLowerCase(Locale.ROOT));
    }
}

