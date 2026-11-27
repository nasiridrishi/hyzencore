package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Schedulers;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Moves due listings into the mailbox, and recovers claims that a dead session reserved but never
 * delivered.
 *
 * <p>Self-rescheduling rather than a fixed-rate timer: every {@link Schedulers} method returns void,
 * so a repeating task can never be cancelled, and this one must stop the moment the module is
 * disabled or it will hit a closed connection pool during shutdown.
 *
 * <p>Nothing is lost if a pass is missed or the database is down for an hour. Expiry derives from
 * {@code expires_at}, not from a timer, so the next reachable pass catches up in one statement. That
 * is also why a restart needs no special handling beyond the catch-up pass on enable.
 */
final class AuctionSweeper {

    private static final Duration COMPLAINT_INTERVAL = Duration.ofMinutes(5);
    // A bulk update leaves a cold visibility map that ANALYZE alone does not fix (AH13).
    private static final Duration VACUUM_INTERVAL = Duration.ofHours(1);

    private final HyzenCore plugin;
    private final AuctionRepository repository;
    private final AuctionSettings settings;
    private final BuyOrders orders;

    private volatile boolean running;
    private final AtomicLong lastComplaint = new AtomicLong();
    private long lastVacuum;
    private int strippedSinceVacuum;

    AuctionSweeper(HyzenCore plugin, AuctionRepository repository, AuctionSettings settings, BuyOrders orders) {
        this.plugin = plugin;
        this.repository = repository;
        this.settings = settings;
        this.orders = orders;
    }

    void start() {
        running = true;
        Schedulers.asyncLater(plugin, this::pass, 10L, TimeUnit.SECONDS);
    }

    void stop() {
        running = false;
    }

    private void pass() {
        if (!running) {
            return;
        }
        sweep(0);
    }

    /** One batch, then the next, until a short batch says the backlog is cleared. */
    private void sweep(int round) {
        repository.expireDue(settings.sweepBatch())
                .thenAccept(expired -> {
                    if (expired > 0) {
                        plugin.getLogger().info("Auction: expired " + expired + " listing(s) into the mailbox.");
                    }
                    if (!running) {
                        return;
                    }
                    if (expired >= settings.sweepBatch() && round < 20) {
                        sweep(round + 1);
                        return;
                    }
                    sweepOrders();
                })
                .exceptionally(error -> {
                    complain("Auction sweep failed: " + rootMessage(error));
                    reschedule();
                    return null;
                });
    }

    private void sweepOrders() {
        orders.sweep(settings.sweepBatch()).whenComplete((ignored, error) -> {
            if (error != null) {
                complain("Buy order sweep failed: " + rootMessage(error));
            }
            if (running) {
                recoverThenReschedule();
            }
        });
    }

    private void recoverThenReschedule() {
        repository.resetStaleReservations(settings.reservationTimeout())
                .thenAccept(released -> {
                    if (released > 0) {
                        plugin.getLogger().warning("Auction: returned " + released
                                + " claim(s) reserved by a session that never delivered them.");
                    }
                    retain(0, 0);
                })
                .exceptionally(error -> {
                    complain("Auction reservation recovery failed: " + rootMessage(error));
                    reschedule();
                    return null;
                });
    }

    private void retain(int round, int total) {
        if (settings.itemRetentionDays() <= 0 || !running) {
            reschedule();
            return;
        }
        repository.stripRetired(settings.itemRetentionDays(), settings.sweepBatch())
                .thenAccept(touched -> {
                    // Two tables share the batch, so a full batch on either one may leave more behind.
                    if (touched >= settings.sweepBatch() && round < 20 && running) {
                        retain(round + 1, total + touched);
                        return;
                    }
                    finishRetention(total + touched);
                })
                .exceptionally(error -> {
                    complain("Auction retention failed: " + rootMessage(error));
                    reschedule();
                    return null;
                });
    }

    private void finishRetention(int stripped) {
        if (stripped > 0) {
            plugin.getLogger().info("Auction: dropped the item data of " + stripped
                    + " finished row(s) older than " + settings.itemRetentionDays() + " days.");
            strippedSinceVacuum += stripped;
        }
        long now = System.currentTimeMillis();
        if (strippedSinceVacuum == 0 || now - lastVacuum < VACUUM_INTERVAL.toMillis()) {
            reschedule();
            return;
        }
        lastVacuum = now;
        strippedSinceVacuum = 0;
        repository.vacuum()
                .thenRun(this::reschedule)
                .exceptionally(error -> {
                    complain("Auction vacuum failed: " + rootMessage(error));
                    reschedule();
                    return null;
                });
    }

    private void reschedule() {
        if (!running) {
            return;
        }
        Schedulers.asyncLater(plugin, this::pass, settings.sweepPeriod().toSeconds(), TimeUnit.SECONDS);
    }

    /** Rate-limited, so an unreachable database does not fill the log at one line a minute. */
    private void complain(String message) {
        long now = System.currentTimeMillis();
        long previous = lastComplaint.get();
        if (now - previous < COMPLAINT_INTERVAL.toMillis() || !lastComplaint.compareAndSet(previous, now)) {
            return;
        }
        plugin.getLogger().warning(message);
    }

    private static String rootMessage(Throwable error) {
        Throwable cause = error.getCause() == null ? error : error.getCause();
        return cause.getClass().getSimpleName() + ": " + cause.getMessage();
    }
}
