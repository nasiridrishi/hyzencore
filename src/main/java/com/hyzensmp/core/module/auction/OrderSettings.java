package com.hyzensmp.core.module.auction;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.MemoryConfiguration;

import java.math.BigDecimal;
import java.time.Duration;

/** Buy order limits, from {@code modules.auction.orders}. */
record OrderSettings(int maxActive, Duration duration, int keepDays, int maxAmount, BigDecimal maxTotal,
                     String menuTitle) {

    // Mirrors the hyzen_buy_orders_price and _amount checks in 020, so a refusal is a message, not a constraint error.
    private static final BigDecimal SCHEMA_MAX_TOTAL = new BigDecimal("1000000000.00");
    private static final int SCHEMA_MAX_AMOUNT = 100_000;

    static OrderSettings from(ConfigurationSection section) {
        ConfigurationSection values = section == null ? new MemoryConfiguration() : section;
        return new OrderSettings(
                Math.max(1, values.getInt("max-active", 5)),
                Duration.ofDays(Math.max(1L, values.getLong("duration-days", 7L))),
                Math.max(0, values.getInt("keep-days", 7)),
                Math.max(1, Math.min(SCHEMA_MAX_AMOUNT, values.getInt("max-amount", 2304))),
                SCHEMA_MAX_TOTAL,
                values.getString("menu-title", "<dark_gray>Buy orders"));
    }
}
