package com.hyzensmp.core.module.combat;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.protection.flags.Flags;
import com.sk89q.worldguard.protection.flags.StateFlag;
import com.sk89q.worldguard.protection.regions.RegionQuery;
import org.bukkit.Location;

/**
 * The only class in the plugin that imports WorldGuard. Reached exclusively through
 * {@link PvpZones#create}, so it is never loaded on a server without WorldGuard installed.
 */
final class WorldGuardPvpZones implements PvpZones {

    private final RegionQuery query;

    WorldGuardPvpZones() {
        this.query = WorldGuard.getInstance().getPlatform().getRegionContainer().createQuery();
    }

    @Override
    public boolean denies(Location location) {
        if (location.getWorld() == null) {
            return false;
        }
        // Null associable: we want the region's own pvp flag, not what membership would grant.
        StateFlag.State state = query.queryState(BukkitAdapter.adapt(location), null, Flags.PVP);
        return state == StateFlag.State.DENY;
    }
}
