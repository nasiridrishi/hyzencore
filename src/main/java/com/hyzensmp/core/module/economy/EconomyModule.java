package com.hyzensmp.core.module.economy;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.ServicePriority;

import java.math.BigDecimal;

/**
 * Economy module: registers HyzenCore as the Vault economy provider and wires the money commands.
 * All balances live in {@link EconomyService} (resident + persisted), so no per-player join load is
 * needed — unknown players simply default to the starting balance until their first deposit.
 */
public final class EconomyModule implements Module {

    private EconomyService economy;

    @Override
    public String id() {
        return "economy";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.economy = new EconomyService(plugin);

        if (plugin.getServer().getPluginManager().getPlugin("Vault") != null) {
            plugin.getServer().getServicesManager().register(
                    Economy.class, new HyzenEconomy(economy), plugin, ServicePriority.Highest);
            plugin.getLogger().info("Registered Vault economy provider (HyzenCore).");
        } else {
            plugin.getLogger().warning("Vault not found; economy commands work but external integration is off.");
        }

        new BalanceCommand(plugin, economy).register("balance");
        new PayCommand(plugin, economy).register("pay");
        new BaltopCommand(plugin, economy).register("baltop");
        new EconomyAdminCommand(plugin, economy).register("economy");
    }

    /** The money service, for other modules (e.g. the shop) that need precise BigDecimal access. */
    public EconomyService economy() {
        return economy;
    }

    // --- shared helpers ---

    /** Parse an amount; null if not a number or more than 2 decimal places. */
    static BigDecimal parseAmount(String raw) {
        try {
            BigDecimal amount = new BigDecimal(raw);
            return amount.scale() > EconomyService.SCALE ? null : amount;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Resolve a name to a player without a blocking Mojang lookup: online first, then cached. */
    static OfflinePlayer resolveOffline(String name) {
        OfflinePlayer online = Bukkit.getPlayerExact(name);
        if (online != null) {
            return online;
        }
        return Bukkit.getOfflinePlayerIfCached(name);
    }
}
