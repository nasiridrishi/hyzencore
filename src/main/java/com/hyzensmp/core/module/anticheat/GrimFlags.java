package com.hyzensmp.core.module.anticheat;

import ac.grim.grimac.api.GrimAPIProvider;
import ac.grim.grimac.api.event.events.FlagEvent;
import com.hyzensmp.core.HyzenCore;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.logging.Level;

/** The only class that imports GrimAC. Reached only once the plugin is known to be installed. */
final class GrimFlags {

    static final String SOURCE = AnticheatModule.GRIM_SOURCE;

    private GrimFlags() {
    }

    /** Subscribes once Grim's API is up; the returned task unsubscribes. */
    static Runnable subscribe(HyzenCore plugin, FlagLog log) {
        AtomicReference<Runnable> unsubscribe = new AtomicReference<>(() -> { });
        GrimAPIProvider.getAsync().thenAccept(api -> {
            FlagEvent.Channel channel = api.getEventBus().get(FlagEvent.class);
            FlagEvent.SupplierHandler handler = (user, check, verbose, cancelled) -> {
                if (!cancelled) {
                    try {
                        log.record(user.getUniqueId(), user.getName(), SOURCE, check.getCheckName(),
                                check.getViolations(), text(verbose));
                    } catch (Throwable failed) {
                        plugin.getLogger().log(Level.WARNING, "Anticheat: could not record a GrimAC flag", failed);
                    }
                }
                return cancelled;
            };
            channel.onFlagSupplier(api.getGrimPlugin(plugin), handler);
            unsubscribe.set(() -> channel.unsubscribe(handler));
            plugin.getLogger().info("Anticheat: recording GrimAC " + api.getGrimVersion() + " flags for /sus.");
        }).exceptionally(failed -> {
            plugin.getLogger().log(Level.WARNING, "Anticheat: could not subscribe to GrimAC flags", failed);
            return null;
        });
        return () -> unsubscribe.get().run();
    }

    private static String text(Supplier<String> verbose) {
        try {
            String value = verbose.get();
            return value == null ? "" : value;
        } catch (RuntimeException unreadable) {
            return "";
        }
    }
}
