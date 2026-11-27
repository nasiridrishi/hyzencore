package com.hyzensmp.core.module.coins;

import com.hyzensmp.core.module.coins.CoinSettings.Tier;
import org.bukkit.Location;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/** One online player's window of signals and part-earned coin. Touched only on that player's thread. */
final class Activity {

    private static final long LOOK_GAP_MS = 250;
    private static final int MIN_CLICK_GAP_TICKS = 2;
    private static final int HELD_USE_TICKS = 4;
    private static final int MAX_CLICK_GAP_TICKS = 40;
    private static final int AIMED_LOOKS = 2;
    private static final float AIM_EPSILON = 0.05f;

    private record Hit(long at, long cell) { }

    final long joinedAt;
    long lastAccrual;
    long retryLoadAt;
    volatile double progress;
    volatile boolean loaded;
    boolean loading;
    // Coins sent to the database but not yet confirmed; folded back into progress if the write fails.
    volatile long pending;
    volatile boolean pendingFailed;
    volatile Tier tier = Tier.AFK;
    volatile String blockedBy = "";

    private final Map<Long, Long> walked = new HashMap<>();
    private final ArrayDeque<Long> looks = new ArrayDeque<>();
    private final Map<Long, Long> blocks = new HashMap<>();
    private final ArrayDeque<Hit> hits = new ArrayDeque<>();
    private final ArrayDeque<Integer> clickGaps = new ArrayDeque<>();
    private final ArrayDeque<Long> clickTimes = new ArrayDeque<>();
    private final ArrayDeque<Boolean> clickAims = new ArrayDeque<>();
    private float lastSwingYaw;
    private float lastSwingPitch;
    private Long stoodAt;
    private int lastSwingTick = Integer.MIN_VALUE;
    private long flaggedUntil;

    Activity(long now) {
        this.joinedAt = now;
        this.lastAccrual = now;
    }

    // Columns, not cells, so falling down a shaft or bouncing on slime in one spot is one block.
    void walkedInto(Location to, long now) {
        stoodAt = column(to);
        walked.put(stoodAt, now);
    }

    void looked(long now) {
        Long last = looks.peekLast();
        if (last == null || now - last >= LOOK_GAP_MS) {
            looks.addLast(now);
        }
    }

    void touchedBlock(Location block, long now) {
        blocks.put(cell(block), now);
    }

    // The spot is where the player last walked to, so a water stream or piston carrying them adds no spots.
    void hit(Location from, long now) {
        if (stoodAt == null) {
            stoodAt = column(from);
        }
        hits.addLast(new Hit(now, stoodAt));
    }

    /** Returns true when this swing completed a run of identical gaps, which is what an autoclicker leaves. */
    boolean swung(int tick, long now, float yaw, float pitch, CoinSettings s) {
        int gap = tick - lastSwingTick;
        lastSwingTick = tick;
        // The move event skips turns under ~10 degrees for a player standing still, so the swing reads the aim too.
        boolean aimed = Math.abs(Location.normalizeYaw(yaw - lastSwingYaw)) + Math.abs(pitch - lastSwingPitch) > AIM_EPSILON;
        lastSwingYaw = yaw;
        lastSwingPitch = pitch;
        // Vanilla repeats a held attack every tick (mining) and a held use every 4 (placing); neither is a click.
        if (gap < MIN_CLICK_GAP_TICKS || gap == HELD_USE_TICKS || gap > MAX_CLICK_GAP_TICKS) {
            return false;
        }
        clickGaps.addLast(gap);
        clickTimes.addLast(now);
        clickAims.addLast(aimed);
        while (clickGaps.size() > s.clickSamples()) {
            clickGaps.removeFirst();
            clickTimes.removeFirst();
            clickAims.removeFirst();
        }
        if (clickGaps.size() < s.clickSamples() || s.clickPenaltySeconds() == 0) {
            return false;
        }
        Map<Integer, Integer> counts = new HashMap<>();
        int mode = 0;
        for (int g : clickGaps) {
            mode = Math.max(mode, counts.merge(g, 1, Integer::sum));
        }
        // Ticks round a fast human's clicks to the same gap too, but a human aims while clicking; a machine does not.
        long aimedSwings = clickAims.stream().filter(Boolean::booleanValue).count();
        if ((double) mode / clickGaps.size() < s.clickSameRatio() || aimedSwings >= AIMED_LOOKS
                || aimedSince(clickTimes.peekFirst()) >= AIMED_LOOKS) {
            return false;
        }
        flaggedUntil = now + s.clickPenaltySeconds() * 1000L;
        clickGaps.clear();
        clickTimes.clear();
        clickAims.clear();
        return true;
    }

    private int aimedSince(long since) {
        int count = 0;
        for (Iterator<Long> times = looks.descendingIterator(); times.hasNext() && times.next() >= since; ) {
            count++;
        }
        return count;
    }

    /** Progress as it should be stored, counting coins whose payout failed. */
    double saved() {
        return progress + (pendingFailed ? pending : 0);
    }

    boolean flagged(long now) {
        return now < flaggedUntil;
    }

    long flaggedUntil() {
        return flaggedUntil;
    }

    void flagUntil(long until) {
        flaggedUntil = Math.max(flaggedUntil, until);
    }

    /** The best tier the window supports. The caller has already ruled out NONE. */
    Tier classify(long now, CoinSettings s) {
        long since = now - s.windowSeconds() * 1000L;
        prune(since);
        if (flagged(now)) {
            return Tier.AFK;
        }
        if (hits.size() >= s.fightingMinHits()) {
            Set<Long> from = new HashSet<>();
            hits.forEach(hit -> from.add(hit.cell()));
            if (from.size() >= s.fightingMinPositions()) {
                return Tier.FIGHTING;
            }
        }
        if (blocks.size() >= s.blocksMinPositions()) {
            return Tier.BLOCKS;
        }
        if (walked.size() >= s.movingMinBlocks() && looks.size() >= s.movingMinLooks()) {
            return Tier.MOVING;
        }
        return Tier.AFK;
    }

    /** For /hc check: what the window holds right now. */
    String describe(long now, CoinSettings s) {
        prune(now - s.windowSeconds() * 1000L);
        Set<Long> from = new HashSet<>();
        hits.forEach(hit -> from.add(hit.cell()));
        return "walked " + walked.size() + "/" + s.movingMinBlocks() + " blocks, looked " + looks.size() + "/"
                + s.movingMinLooks() + ", blocks " + blocks.size() + "/" + s.blocksMinPositions() + ", hits "
                + hits.size() + "/" + s.fightingMinHits() + " from " + from.size() + "/" + s.fightingMinPositions()
                + " spots" + (flagged(now) ? ", autoclicker penalty " + (flaggedUntil - now) / 1000 + "s" : "");
    }

    private void prune(long since) {
        prune(walked, since);
        prune(blocks, since);
        while (!looks.isEmpty() && looks.peekFirst() < since) {
            looks.removeFirst();
        }
        while (!hits.isEmpty() && hits.peekFirst().at() < since) {
            hits.removeFirst();
        }
    }

    private static void prune(Map<Long, Long> seen, long since) {
        Iterator<Long> times = seen.values().iterator();
        while (times.hasNext()) {
            if (times.next() < since) {
                times.remove();
            }
        }
    }

    /** One block in one world. Worlds are folded in by name hash; a cross-world clash only merges two cells. */
    static long cell(Location at) {
        return key(at, at.getBlockY());
    }

    static long column(Location at) {
        return key(at, 0);
    }

    private static long key(Location at, int blockY) {
        long x = at.getBlockX() & 0x3FFFFFFL;
        long z = at.getBlockZ() & 0x3FFFFFFL;
        long y = blockY & 0xFFFL;
        long world = at.getWorld() == null ? 0 : at.getWorld().getName().hashCode();
        return ((x << 38) | (z << 12) | y) ^ (world * 0x9E3779B97F4A7C15L);
    }
}
