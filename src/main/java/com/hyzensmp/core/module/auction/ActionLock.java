package com.hyzensmp.core.module.auction;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One auction action per player at a time.
 *
 * <p>Every mutation here spans an async round trip, and a GUI makes double-clicks likely, so without
 * this a player can start a second sell while the first is still in flight. The database enforces
 * the caps, but nothing else stops two listings from one item.
 *
 * <p>Entries carry the time they were taken and expire, because a release lost to a crash or a
 * dropped future would otherwise lock a player out of the auction house until the next restart.
 */
final class ActionLock {

    private final Map<UUID, Long> held = new ConcurrentHashMap<>();
    private final long timeoutMillis;

    ActionLock(long timeoutMillis) {
        this.timeoutMillis = timeoutMillis;
    }

    boolean acquire(UUID player) {
        long now = System.currentTimeMillis();
        Long since = held.putIfAbsent(player, now);
        if (since == null) {
            return true;
        }
        return now - since >= timeoutMillis && held.replace(player, since, now);
    }

    void release(UUID player) {
        held.remove(player);
    }
}
