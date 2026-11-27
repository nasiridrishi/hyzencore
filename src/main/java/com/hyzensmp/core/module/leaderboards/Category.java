package com.hyzensmp.core.module.leaderboards;

import com.hyzensmp.core.module.economy.EconomyService;
import org.bukkit.Material;
import org.bukkit.Statistic;

import java.math.BigDecimal;
import java.util.Locale;

enum Category {

    MONEY("money", "money", "Money", Material.GOLD_INGOT, null),
    KILLS("kills", "kills", "Player kills", Material.IRON_SWORD, Statistic.PLAYER_KILLS),
    MOB_KILLS("mobkills", "mob_kills", "Mob kills", Material.ZOMBIE_HEAD, Statistic.MOB_KILLS),
    PLAYTIME("playtime", "playtime", "Playtime", Material.CLOCK, Statistic.PLAY_ONE_MINUTE);

    static final Category[] STATS = {KILLS, MOB_KILLS, PLAYTIME};

    final String id;
    /** The {@code stat} column in Postgres. */
    final String column;
    final String label;
    final Material icon;
    final Statistic statistic;

    Category(String id, String column, String label, Material icon, Statistic statistic) {
        this.id = id;
        this.column = column;
        this.label = label;
        this.icon = icon;
        this.statistic = statistic;
    }

    String format(BigDecimal value, EconomyService economy) {
        long whole = value.longValue();
        return switch (this) {
            case MONEY -> economy == null ? value.toPlainString() : economy.format(value);
            case KILLS -> whole + (whole == 1 ? " kill" : " kills");
            case MOB_KILLS -> whole + (whole == 1 ? " mob" : " mobs");
            case PLAYTIME -> duration(whole / 20);
        };
    }

    static String duration(long seconds) {
        if (seconds < 60) {
            return seconds + "s";
        }
        long minutes = seconds / 60;
        if (minutes < 60) {
            return minutes + "m";
        }
        long hours = minutes / 60;
        if (hours < 24) {
            return hours + "h " + (minutes % 60) + "m";
        }
        return (hours / 24) + "d " + (hours % 24) + "h";
    }

    static Category of(String raw) {
        String id = raw.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
        for (Category category : values()) {
            if (category.id.equals(id)) {
                return category;
            }
        }
        return switch (id) {
            case "balance", "bal" -> MONEY;
            case "pvp", "playerkills" -> KILLS;
            case "mobs" -> MOB_KILLS;
            case "time", "playedtime" -> PLAYTIME;
            default -> null;
        };
    }

    static Category ofColumn(String column) {
        for (Category category : values()) {
            if (category.column.equals(column)) {
                return category;
            }
        }
        return null;
    }
}
