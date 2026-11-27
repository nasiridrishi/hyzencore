package com.hyzensmp.core.module.rewards;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** A cached view for display and for skipping work; the database decides every claim. */
final class RewardState {

    final Set<String> claimed = ConcurrentHashMap.newKeySet();
    volatile boolean loaded;
    volatile int streak;
    volatile int best;
    volatile LocalDate lastDay;
    volatile BigDecimal sold = BigDecimal.ZERO;

    boolean claimedOn(LocalDate day) {
        return lastDay != null && !lastDay.isBefore(day);
    }

    /** The streak as it stands today: a missed day means the next claim starts over. */
    int liveStreak(LocalDate today) {
        return lastDay != null && !lastDay.isBefore(today.minusDays(1)) ? streak : 0;
    }

    int nextStreakDay(LocalDate today) {
        return lastDay != null && lastDay.equals(today.minusDays(1)) ? streak + 1 : 1;
    }
}
