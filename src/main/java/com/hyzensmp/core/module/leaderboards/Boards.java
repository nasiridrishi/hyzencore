package com.hyzensmp.core.module.leaderboards;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Immutable, so menus and placeholders read it from any thread while the next one is built. */
final class Boards {

    record Entry(UUID uuid, String name, BigDecimal value) { }

    /** One player's current figure and the baseline of each resetting period, as read from Postgres. */
    record Row(UUID uuid, Category category, BigDecimal value, Map<Period, BigDecimal> baselines) { }

    /** A live figure for one player on one category. A null {@code value} drops their row; a null {@code name} keeps the known one. */
    record Change(BigDecimal value, String name, boolean hidden) { }

    record Board(List<Entry> entries, Map<UUID, Integer> ranks) {

        Entry at(int rank) {
            return rank >= 1 && rank <= entries.size() ? entries.get(rank - 1) : null;
        }

        int rankOf(UUID uuid) {
            return ranks.getOrDefault(uuid, 0);
        }

        Entry of(UUID uuid) {
            return at(rankOf(uuid));
        }
    }

    static final Boards EMPTY = new Boards(Map.of(), Map.of(), Map.of(), Set.of(), BigDecimal.ZERO, Instant.EPOCH);

    private static final Board NO_BOARD = new Board(List.of(), Map.of());

    private static final Comparator<Entry> ORDER = Comparator.comparing(Entry::value).reversed()
            .thenComparing(entry -> entry.name() == null ? "~" : entry.name(), String.CASE_INSENSITIVE_ORDER)
            .thenComparing(Entry::uuid);

    private final Map<Category, Map<Period, Board>> boards;
    /** Every row read, hidden players included, so a live change always has its baselines. */
    private final Map<Category, Map<UUID, Row>> rows;
    private final Map<UUID, String> names;
    private final Set<UUID> hidden;
    private final BigDecimal startingBalance;
    final Instant computedAt;

    private Boards(Map<Category, Map<Period, Board>> boards, Map<Category, Map<UUID, Row>> rows,
                   Map<UUID, String> names, Set<UUID> hidden, BigDecimal startingBalance, Instant computedAt) {
        this.boards = boards;
        this.rows = rows;
        this.names = names;
        this.hidden = hidden;
        this.startingBalance = startingBalance;
        this.computedAt = computedAt;
    }

    Board get(Category category, Period period) {
        Map<Period, Board> byPeriod = boards.get(category);
        Board board = byPeriod == null ? null : byPeriod.get(period);
        return board == null ? NO_BOARD : board;
    }

    Row row(Category category, UUID uuid) {
        Map<UUID, Row> byPlayer = rows.get(category);
        return byPlayer == null ? null : byPlayer.get(uuid);
    }

    boolean hidden(UUID uuid) {
        return hidden.contains(uuid);
    }

    String name(UUID uuid) {
        return names.get(uuid);
    }

    /** Only a positive figure places, so a player who lost money or did nothing this period is not listed. */
    static Boards compute(List<Row> rows, Map<UUID, String> names, Set<UUID> hidden, BigDecimal startingBalance) {
        Map<Category, Map<UUID, Row>> byCategory = new EnumMap<>(Category.class);
        Map<Category, Map<Period, List<Entry>>> lists = new EnumMap<>(Category.class);
        for (Row row : rows) {
            byCategory.computeIfAbsent(row.category(), c -> new HashMap<>()).put(row.uuid(), row);
            if (hidden.contains(row.uuid())) {
                continue;
            }
            Map<Period, List<Entry>> byPeriod = lists.computeIfAbsent(row.category(), c -> new EnumMap<>(Period.class));
            for (Period period : Period.values()) {
                BigDecimal value = figure(row, period, startingBalance);
                if (value.signum() > 0) {
                    byPeriod.computeIfAbsent(period, p -> new ArrayList<>())
                            .add(new Entry(row.uuid(), names.get(row.uuid()), value));
                }
            }
        }
        Map<Category, Map<Period, Board>> out = new EnumMap<>(Category.class);
        for (Map.Entry<Category, Map<Period, List<Entry>>> category : lists.entrySet()) {
            Map<Period, Board> byPeriod = new EnumMap<>(Period.class);
            for (Map.Entry<Period, List<Entry>> period : category.getValue().entrySet()) {
                List<Entry> sorted = period.getValue();
                sorted.sort(ORDER);
                byPeriod.put(period.getKey(), board(sorted));
            }
            out.put(category.getKey(), byPeriod);
        }
        return new Boards(out, byCategory, Map.copyOf(names), Set.copyOf(hidden), startingBalance, Instant.now());
    }

    /** A copy with {@code changes} merged in: untouched boards are shared, touched ones cost one linear pass. */
    Boards update(Map<Category, Map<UUID, Change>> changes) {
        if (changes.isEmpty()) {
            return this;
        }
        Map<UUID, String> nextNames = names;
        Set<UUID> nextHidden = hidden;
        Map<Category, Map<UUID, Row>> nextRows = new EnumMap<>(Category.class);
        nextRows.putAll(rows);
        Map<Category, Map<Period, Board>> nextBoards = new EnumMap<>(Category.class);
        nextBoards.putAll(boards);
        for (Map.Entry<Category, Map<UUID, Change>> category : changes.entrySet()) {
            for (Map.Entry<UUID, Change> change : category.getValue().entrySet()) {
                UUID uuid = change.getKey();
                String name = change.getValue().name();
                if (name != null && !name.equals(nextNames.get(uuid))) {
                    nextNames = nextNames == names ? new HashMap<>(names) : nextNames;
                    nextNames.put(uuid, name);
                }
                if (change.getValue().hidden() != nextHidden.contains(uuid)) {
                    nextHidden = nextHidden == hidden ? new HashSet<>(hidden) : nextHidden;
                    if (change.getValue().hidden()) {
                        nextHidden.add(uuid);
                    } else {
                        nextHidden.remove(uuid);
                    }
                }
            }
        }
        for (Map.Entry<Category, Map<UUID, Change>> category : changes.entrySet()) {
            Category key = category.getKey();
            Map<UUID, Row> byPlayer = new HashMap<>(rows.getOrDefault(key, Map.of()));
            Map<Period, Map<UUID, Entry>> replaced = new EnumMap<>(Period.class);
            for (Map.Entry<UUID, Change> change : category.getValue().entrySet()) {
                UUID uuid = change.getKey();
                Row old = byPlayer.get(uuid);
                Row row = change.getValue().value() == null ? null
                        : new Row(uuid, key, change.getValue().value(), old == null ? Map.of() : old.baselines());
                if (row == null) {
                    byPlayer.remove(uuid);
                } else {
                    byPlayer.put(uuid, row);
                }
                for (Period period : Period.values()) {
                    Entry entry = null;
                    if (row != null && !nextHidden.contains(uuid)) {
                        BigDecimal value = figure(row, period, startingBalance);
                        entry = value.signum() > 0 ? new Entry(uuid, nextNames.get(uuid), value) : null;
                    }
                    replaced.computeIfAbsent(period, p -> new HashMap<>()).put(uuid, entry);
                }
            }
            nextRows.put(key, byPlayer);
            Map<Period, Board> byPeriod = new EnumMap<>(Period.class);
            byPeriod.putAll(boards.getOrDefault(key, Map.of()));
            for (Map.Entry<Period, Map<UUID, Entry>> period : replaced.entrySet()) {
                byPeriod.put(period.getKey(), merge(get(key, period.getKey()), period.getValue()));
            }
            nextBoards.put(key, byPeriod);
        }
        return new Boards(nextBoards, nextRows, nextNames, nextHidden, startingBalance, Instant.now());
    }

    private static Board merge(Board old, Map<UUID, Entry> replaced) {
        List<Entry> fresh = new ArrayList<>(replaced.size());
        for (Entry entry : replaced.values()) {
            if (entry != null) {
                fresh.add(entry);
            }
        }
        fresh.sort(ORDER);
        List<Entry> out = new ArrayList<>(old.entries().size() + fresh.size());
        int next = 0;
        for (Entry entry : old.entries()) {
            if (replaced.containsKey(entry.uuid())) {
                continue;
            }
            while (next < fresh.size() && ORDER.compare(fresh.get(next), entry) < 0) {
                out.add(fresh.get(next++));
            }
            out.add(entry);
        }
        out.addAll(fresh.subList(next, fresh.size()));
        return board(out);
    }

    private static Board board(List<Entry> sorted) {
        Map<UUID, Integer> ranks = new HashMap<>(sorted.size() * 2);
        for (int i = 0; i < sorted.size(); i++) {
            ranks.put(sorted.get(i).uuid(), i + 1);
        }
        return new Board(List.copyOf(sorted), Map.copyOf(ranks));
    }

    private static BigDecimal figure(Row row, Period period, BigDecimal startingBalance) {
        if (!period.resets()) {
            return row.value();
        }
        BigDecimal base = row.baselines().get(period);
        if (base == null) {
            base = row.category() == Category.MONEY ? startingBalance : BigDecimal.ZERO;
        }
        return row.value().subtract(base);
    }
}
