package com.hyzensmp.core.module.leaderboards;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.IsoFields;
import java.time.temporal.TemporalAdjusters;
import java.util.Locale;

/** Resets fall on UTC boundaries: midnight, Monday (ISO week) and the 1st of the month. */
enum Period {

    DAILY("daily", "Daily", "today"),
    WEEKLY("weekly", "Weekly", "this week"),
    MONTHLY("monthly", "Monthly", "this month"),
    ALL_TIME("alltime", "All time", "of all time");

    static final Period[] RESETTING = {DAILY, WEEKLY, MONTHLY};

    final String id;
    final String label;
    final String phrase;

    Period(String id, String label, String phrase) {
        this.id = id;
        this.label = label;
        this.phrase = phrase;
    }

    boolean resets() {
        return this != ALL_TIME;
    }

    /** Names the period containing {@code now}, e.g. 2026-10-30, 2026-W44, 2026-10. */
    String key(Instant now) {
        LocalDate day = now.atZone(ZoneOffset.UTC).toLocalDate();
        return switch (this) {
            case DAILY -> day.toString();
            case WEEKLY -> String.format(Locale.ROOT, "%d-W%02d",
                    day.get(IsoFields.WEEK_BASED_YEAR), day.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR));
            case MONTHLY -> String.format(Locale.ROOT, "%d-%02d", day.getYear(), day.getMonthValue());
            case ALL_TIME -> "all";
        };
    }

    /** When the period after the one containing {@code now} begins, or null if it never resets. */
    Instant next(Instant now) {
        LocalDate day = now.atZone(ZoneOffset.UTC).toLocalDate();
        LocalDate start = switch (this) {
            case DAILY -> day.plusDays(1);
            case WEEKLY -> day.with(TemporalAdjusters.next(DayOfWeek.MONDAY));
            case MONTHLY -> day.with(TemporalAdjusters.firstDayOfNextMonth());
            case ALL_TIME -> null;
        };
        return start == null ? null : start.atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    String schedule() {
        return switch (this) {
            case DAILY -> "Resets every day at 00:00 UTC";
            case WEEKLY -> "Resets every Monday at 00:00 UTC";
            case MONTHLY -> "Resets on the 1st at 00:00 UTC";
            case ALL_TIME -> "Never resets";
        };
    }

    static Period of(String raw) {
        String id = raw.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
        for (Period period : values()) {
            if (period.id.equals(id) || (period == ALL_TIME && (id.equals("all") || id.equals("total")))) {
                return period;
            }
        }
        return null;
    }
}
