package com.hyzensmp.core.module.moderation;

import java.time.Duration;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Ban lengths as staff type them ({@code 30m}, {@code 7d}, {@code 1d12h}) and as players read them. */
public final class Durations {

    private static final Pattern PART = Pattern.compile("(\\d{1,6})([smhdw])");
    private static final long[] UNIT_SECONDS = {604_800L, 86_400L, 3_600L, 60L, 1L};
    private static final String[] UNIT_NAMES = {"w", "d", "h", "m", "s"};

    private Durations() {
    }

    /** Null unless the whole token is one or more number+unit parts adding up to more than zero. */
    public static Duration parse(String raw) {
        String text = raw.toLowerCase(Locale.ROOT);
        Matcher part = PART.matcher(text);
        int position = 0;
        long seconds = 0;
        try {
            while (part.find()) {
                if (part.start() != position) {
                    return null;
                }
                position = part.end();
                seconds = Math.addExact(seconds, Math.multiplyExact(Long.parseLong(part.group(1)), unit(part.group(2))));
            }
        } catch (ArithmeticException overflow) {
            return null;
        }
        return position == 0 || position != text.length() || seconds <= 0 ? null : Duration.ofSeconds(seconds);
    }

    /** The two largest non-zero units, e.g. {@code 6d 23h}, so a countdown stays readable. */
    public static String format(Duration duration) {
        long left = Math.max(1, duration.toSeconds());
        StringBuilder out = new StringBuilder();
        int shown = 0;
        for (int i = 0; i < UNIT_SECONDS.length && shown < 2; i++) {
            long amount = left / UNIT_SECONDS[i];
            if (amount == 0) {
                continue;
            }
            left -= amount * UNIT_SECONDS[i];
            out.append(shown++ == 0 ? "" : " ").append(amount).append(UNIT_NAMES[i]);
        }
        return out.toString();
    }

    private static long unit(String suffix) {
        return switch (suffix) {
            case "w" -> 604_800L;
            case "d" -> 86_400L;
            case "h" -> 3_600L;
            case "m" -> 60L;
            default -> 1L;
        };
    }
}
