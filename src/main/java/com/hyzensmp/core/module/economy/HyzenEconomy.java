package com.hyzensmp.core.module.economy;

import net.milkbowl.vault.economy.AbstractEconomy;
import net.milkbowl.vault.economy.EconomyResponse;
import net.milkbowl.vault.economy.EconomyResponse.ResponseType;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * Vault economy provider backed by {@link EconomyService}. We implement the {@link OfflinePlayer}
 * methods with direct UUID logic (no name lookups) and the legacy String-name methods with a
 * non-blocking cached resolution, since modern consumers use the OfflinePlayer overloads.
 * Banks are unsupported.
 */
public final class HyzenEconomy extends AbstractEconomy {

    private final EconomyService economy;

    public HyzenEconomy(EconomyService economy) {
        this.economy = economy;
    }

    @Override
    public boolean isEnabled() {
        return true;
    }

    @Override
    public String getName() {
        return "HyzenCore";
    }

    @Override
    public boolean hasBankSupport() {
        return false;
    }

    @Override
    public int fractionalDigits() {
        return EconomyService.SCALE;
    }

    @Override
    public String format(double amount) {
        return economy.format(BigDecimal.valueOf(amount));
    }

    @Override
    public String currencyNamePlural() {
        return economy.currencyName(BigDecimal.TEN);
    }

    @Override
    public String currencyNameSingular() {
        return economy.currencyName(BigDecimal.ONE);
    }

    // --- OfflinePlayer methods (primary, UUID-based) ---

    @Override
    public boolean hasAccount(OfflinePlayer player) {
        return true;
    }

    @Override
    public boolean hasAccount(OfflinePlayer player, String worldName) {
        return true;
    }

    @Override
    public double getBalance(OfflinePlayer player) {
        return economy.balance(player.getUniqueId()).doubleValue();
    }

    @Override
    public double getBalance(OfflinePlayer player, String world) {
        return getBalance(player);
    }

    @Override
    public boolean has(OfflinePlayer player, double amount) {
        return economy.has(player.getUniqueId(), BigDecimal.valueOf(amount));
    }

    @Override
    public boolean has(OfflinePlayer player, String world, double amount) {
        return has(player, amount);
    }

    @Override
    public EconomyResponse withdrawPlayer(OfflinePlayer player, double amount) {
        return respond(player.getUniqueId(), economy.withdraw(player.getUniqueId(), BigDecimal.valueOf(amount)), amount);
    }

    @Override
    public EconomyResponse withdrawPlayer(OfflinePlayer player, String world, double amount) {
        return withdrawPlayer(player, amount);
    }

    @Override
    public EconomyResponse depositPlayer(OfflinePlayer player, double amount) {
        return respond(player.getUniqueId(), economy.deposit(player.getUniqueId(), BigDecimal.valueOf(amount)), amount);
    }

    @Override
    public EconomyResponse depositPlayer(OfflinePlayer player, String world, double amount) {
        return depositPlayer(player, amount);
    }

    @Override
    public boolean createPlayerAccount(OfflinePlayer player) {
        return true;
    }

    @Override
    public boolean createPlayerAccount(OfflinePlayer player, String world) {
        return true;
    }

    // --- legacy String-name methods (rarely used; non-blocking resolution) ---

    private UUID resolve(String name) {
        OfflinePlayer online = Bukkit.getPlayerExact(name);
        if (online != null) {
            return online.getUniqueId();
        }
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
        return cached == null ? null : cached.getUniqueId();
    }

    @Override
    public boolean hasAccount(String playerName) {
        return true;
    }

    @Override
    public boolean hasAccount(String playerName, String worldName) {
        return true;
    }

    @Override
    public double getBalance(String playerName) {
        UUID uuid = resolve(playerName);
        return uuid == null ? economy.startingBalance().doubleValue() : economy.balance(uuid).doubleValue();
    }

    @Override
    public double getBalance(String playerName, String world) {
        return getBalance(playerName);
    }

    @Override
    public boolean has(String playerName, double amount) {
        UUID uuid = resolve(playerName);
        return uuid != null && economy.has(uuid, BigDecimal.valueOf(amount));
    }

    @Override
    public boolean has(String playerName, String worldName, double amount) {
        return has(playerName, amount);
    }

    @Override
    public EconomyResponse withdrawPlayer(String playerName, double amount) {
        UUID uuid = resolve(playerName);
        if (uuid == null) {
            return new EconomyResponse(0, 0, ResponseType.FAILURE, "Unknown player");
        }
        return respond(uuid, economy.withdraw(uuid, BigDecimal.valueOf(amount)), amount);
    }

    @Override
    public EconomyResponse withdrawPlayer(String playerName, String worldName, double amount) {
        return withdrawPlayer(playerName, amount);
    }

    @Override
    public EconomyResponse depositPlayer(String playerName, double amount) {
        UUID uuid = resolve(playerName);
        if (uuid == null) {
            return new EconomyResponse(0, 0, ResponseType.FAILURE, "Unknown player");
        }
        return respond(uuid, economy.deposit(uuid, BigDecimal.valueOf(amount)), amount);
    }

    @Override
    public EconomyResponse depositPlayer(String playerName, String worldName, double amount) {
        return depositPlayer(playerName, amount);
    }

    @Override
    public boolean createPlayerAccount(String playerName) {
        return true;
    }

    @Override
    public boolean createPlayerAccount(String playerName, String worldName) {
        return true;
    }

    private EconomyResponse respond(UUID uuid, EconomyService.Result result, double amount) {
        double balance = economy.balance(uuid).doubleValue();
        return switch (result) {
            case OK -> new EconomyResponse(amount, balance, ResponseType.SUCCESS, null);
            case INSUFFICIENT_FUNDS -> new EconomyResponse(0, balance, ResponseType.FAILURE, "Insufficient funds");
            case INVALID_AMOUNT -> new EconomyResponse(0, balance, ResponseType.FAILURE, "Invalid amount");
            case NOT_READY -> new EconomyResponse(0, balance, ResponseType.FAILURE, "Economy is still loading");
            case UNAVAILABLE -> new EconomyResponse(0, balance, ResponseType.FAILURE, "Economy storage is unavailable");
        };
    }

    // --- banks: unsupported ---

    private EconomyResponse noBanks() {
        return new EconomyResponse(0, 0, ResponseType.NOT_IMPLEMENTED, "Banks are not supported");
    }

    @Override
    public EconomyResponse createBank(String name, String player) {
        return noBanks();
    }

    @Override
    public EconomyResponse createBank(String name, OfflinePlayer player) {
        return noBanks();
    }

    @Override
    public EconomyResponse deleteBank(String name) {
        return noBanks();
    }

    @Override
    public EconomyResponse bankBalance(String name) {
        return noBanks();
    }

    @Override
    public EconomyResponse bankHas(String name, double amount) {
        return noBanks();
    }

    @Override
    public EconomyResponse bankWithdraw(String name, double amount) {
        return noBanks();
    }

    @Override
    public EconomyResponse bankDeposit(String name, double amount) {
        return noBanks();
    }

    @Override
    public EconomyResponse isBankOwner(String name, String playerName) {
        return noBanks();
    }

    @Override
    public EconomyResponse isBankOwner(String name, OfflinePlayer player) {
        return noBanks();
    }

    @Override
    public EconomyResponse isBankMember(String name, String playerName) {
        return noBanks();
    }

    @Override
    public EconomyResponse isBankMember(String name, OfflinePlayer player) {
        return noBanks();
    }

    @Override
    public List<String> getBanks() {
        return List.of();
    }
}
