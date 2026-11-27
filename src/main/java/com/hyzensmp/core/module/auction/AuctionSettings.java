package com.hyzensmp.core.module.auction;

import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.MemoryConfiguration;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Config-derived limits, read once at enable. One place for AH4-AH6 to read the ruleset from.
 */
public record AuctionSettings(Duration listingDuration, BigDecimal minPrice, BigDecimal maxPrice,
                              BigDecimal feePercent, int defaultListingCap, int mailboxCap,
                              Duration sweepPeriod, int sweepBatch, Duration reservationTimeout,
                              String menuTitle, int menuRows, int pageBuffer, String sellTitle,
                              String buyTitle, String searchTitle, String mailboxTitle,
                              Duration claimDelay,
                              Duration altGuardWindow, int altGuardTrades,
                              BigDecimal altGuardValue,
                              Set<Material> blockedItems, Set<String> blockedNames,
                              List<String> unknownBlockedItems, int itemRetentionDays) {

    /**
     * The schema checks {@code price >= 2.00 AND price <= 1000000000.00} in SQL. Config is clamped
     * into that range rather than trusted, or a widened bound turns every listing into an opaque
     * constraint violation at insert time instead of a clear refusal at validation time.
     */
    private static final BigDecimal SCHEMA_MIN_PRICE = new BigDecimal("2.00");
    private static final BigDecimal SCHEMA_MAX_PRICE = new BigDecimal("1000000000.00");

    static AuctionSettings from(ConfigurationSection section) {
        ConfigurationSection values = section == null ? new MemoryConfiguration() : section;

        BigDecimal min = clamp(money(values.getDouble("min-price", 2.0)));
        BigDecimal max = clamp(money(values.getDouble("max-price", 1_000_000_000.0)));
        if (min.compareTo(max) > 0) {
            min = SCHEMA_MIN_PRICE;
            max = SCHEMA_MAX_PRICE;
        }

        Set<Material> blockedItems = EnumSet.noneOf(Material.class);
        List<String> unknown = new ArrayList<>();
        for (String raw : values.getStringList("blocked-items")) {
            Material material = Material.matchMaterial(raw);
            if (material == null) {
                unknown.add(raw);
            } else {
                blockedItems.add(material);
            }
        }

        Set<String> blockedNames = new LinkedHashSet<>();
        for (String raw : values.getStringList("blocked-names")) {
            String word = raw.trim().toLowerCase(Locale.ROOT);
            if (!word.isEmpty()) {
                blockedNames.add(word);
            }
        }

        return new AuctionSettings(
                Duration.ofMinutes(Math.max(1L, values.getLong("listing-minutes", 1440L))),
                min,
                max,
                money(values.getDouble("fee-percent", 0.0)),
                Math.max(1, values.getInt("default-listing-cap", 20)),
                Math.max(1, values.getInt("mailbox-cap", 100)),
                Duration.ofSeconds(Math.max(10L, values.getLong("sweep-seconds", 60L))),
                Math.max(1, values.getInt("sweep-batch", 200)),
                Duration.ofMinutes(Math.max(1L, values.getLong("reservation-timeout-minutes", 5L))),
                values.getString("menu-title", "<dark_gray>Auction House"),
                Math.max(2, Math.min(6, values.getInt("menu-rows", 6))),
                Math.max(1, values.getInt("page-buffer", 3)),
                values.getString("sell-title", "<dark_gray>Price your item"),
                values.getString("buy-title", "<dark_gray>Confirm purchase"),
                values.getString("search-title", "<dark_gray>Search the auction house"),
                values.getString("mailbox-title", "<dark_gray>Your mailbox"),
                Duration.ofSeconds(Math.max(0L, values.getLong("claim-delay-seconds", 0L))),
                Duration.ofHours(Math.max(1L, values.getLong("alt-guard-window-hours", 6L))),
                Math.max(1, values.getInt("alt-guard-trades", 5)),
                money(values.getDouble("alt-guard-value", 250000.0)),
                Set.copyOf(blockedItems),
                Set.copyOf(blockedNames),
                List.copyOf(unknown),
                Math.max(0, values.getInt("item-retention-days", 30)));
    }

    /** Content slots per GUI page. The last row is the nav bar. */
    public int slotsPerPage() {
        return (menuRows - 1) * 9;
    }

    /** The seller keeps this much of {@code price}. Equal to price while the fee is 0. */
    public BigDecimal payoutFor(BigDecimal price) {
        if (feePercent.signum() <= 0) {
            return price;
        }
        BigDecimal kept = price.subtract(price.multiply(feePercent).movePointLeft(2))
                .setScale(2, RoundingMode.DOWN);
        // The schema requires a payout above zero, so a 100% fee still leaves a cent.
        return kept.signum() <= 0 ? new BigDecimal("0.01") : kept;
    }

    private static BigDecimal clamp(BigDecimal price) {
        return price.max(SCHEMA_MIN_PRICE).min(SCHEMA_MAX_PRICE);
    }

    private static BigDecimal money(double raw) {
        return BigDecimal.valueOf(raw).setScale(2, RoundingMode.HALF_UP);
    }
}
