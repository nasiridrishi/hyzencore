package com.hyzensmp.core.module.bounty;

import com.hyzensmp.core.module.economy.EconomyService;
import org.bukkit.configuration.ConfigurationSection;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** {@code modules.bounty}, read at each use so a config reload applies at once. */
record BountySettings(BigDecimal minAmount, BigDecimal feePercent, boolean blockSameIp, int ipHistoryDays) {

    static final BigDecimal MAX_AMOUNT = new BigDecimal("1000000000.00");

    static BountySettings from(ConfigurationSection section) {
        if (section == null) {
            return new BountySettings(new BigDecimal("100.00"), BigDecimal.ZERO, true, 30);
        }
        BigDecimal min = BigDecimal.valueOf(Math.max(0.01, section.getDouble("min-amount", 100)))
                .setScale(EconomyService.SCALE, RoundingMode.HALF_UP);
        BigDecimal fee = BigDecimal.valueOf(Math.max(0, section.getDouble("fee-percent", 0)));
        return new BountySettings(min, fee, section.getBoolean("block-same-ip", true),
                Math.max(0, section.getInt("ip-history-days", 30)));
    }

    /** What the placer pays on top of {@code amount}; it goes to nobody. */
    BigDecimal feeFor(BigDecimal amount) {
        return amount.multiply(feePercent).divide(BigDecimal.valueOf(100), EconomyService.SCALE, RoundingMode.HALF_UP);
    }
}
