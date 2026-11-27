package com.hyzensmp.core.module.combat;

import org.bukkit.Location;
import org.bukkit.plugin.Plugin;

/**
 * Whether PvP is denied at a location, so the combat module can stop a tagged player walking into a
 * safe zone. WorldGuard is a soft dependency: this resolves to {@link #NONE} when it is absent or
 * unusable, and the combat module runs on without zone checking rather than failing to enable.
 */
interface PvpZones {

    PvpZones NONE = location -> false;

    boolean denies(Location location);

    /**
     * The WorldGuard-backed implementation, or {@link #NONE}. Every WorldGuard import lives in
     * {@link WorldGuardPvpZones}, which is only touched once the plugin is known to be present, so a
     * server without WorldGuard never loads the class.
     */
    static PvpZones create(Plugin plugin) {
        if (plugin.getServer().getPluginManager().getPlugin("WorldGuard") == null) {
            return NONE;
        }
        try {
            return new WorldGuardPvpZones();
        } catch (Throwable unusable) {
            plugin.getLogger().warning("WorldGuard is installed but unusable ("
                    + unusable + "); combat safe-zone entry will not be blocked.");
            return NONE;
        }
    }
}
