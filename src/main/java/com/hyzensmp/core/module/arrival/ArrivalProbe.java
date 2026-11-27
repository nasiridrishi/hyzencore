package com.hyzensmp.core.module.arrival;

import com.hyzensmp.core.HyzenCore;
import org.bukkit.event.HandlerList;
import org.bukkit.event.EventPriority;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredListener;

import java.util.function.Consumer;

/** TEMPORARY. Proves the arrival listener is bound, the one failure that is otherwise silent. */
public final class ArrivalProbe {

    private static final String EVENT_CLASS = "eu.kotori.justRTP.events.PlayerPostRTPEvent";

    private ArrivalProbe() {
    }

    public static void run(HyzenCore plugin, Consumer<String> log) {
        log.accept("== arrival protection ==");
        if (!(plugin.modules().get("arrival") instanceof ArrivalModule)) {
            log.accept("   FAIL   module is not enabled");
            return;
        }
        log.accept("   ok     module enabled");

        Plugin justRtp = plugin.getServer().getPluginManager().getPlugin("JustRTP");
        if (justRtp == null) {
            log.accept("   skip   JustRTP absent, protection is inert by design");
            return;
        }
        log.accept("   ok     JustRTP present: " + justRtp.getDescription().getFullName());

        Class<?> event;
        try {
            event = Class.forName(EVENT_CLASS, false, justRtp.getClass().getClassLoader());
        } catch (ClassNotFoundException missing) {
            log.accept("   FAIL   " + EVENT_CLASS + " not found; JustRTP changed it");
            return;
        }
        log.accept("   ok     event class resolves from JustRTP's classloader");

        HandlerList handlers;
        try {
            handlers = (HandlerList) event.getMethod("getHandlerList").invoke(null);
        } catch (ReflectiveOperationException | ClassCastException broken) {
            log.accept("   FAIL   getHandlerList unusable: " + broken);
            return;
        }

        RegisteredListener ours = null;
        for (RegisteredListener registered : handlers.getRegisteredListeners()) {
            if (registered.getPlugin() == plugin) {
                ours = registered;
            }
        }
        if (ours == null) {
            log.accept("   FAIL   HyzenCore is NOT registered; arrivals would silently do nothing");
            return;
        }
        log.accept("   ok     HyzenCore registered at " + ours.getPriority()
                + (ours.getPriority() == EventPriority.MONITOR ? "" : " (expected MONITOR)"));

        int duration = plugin.getConfig().getInt("modules.arrival.duration-seconds", 10);
        log.accept("   ok     config: " + duration + "s"
                + ", end-on-pvp=" + plugin.getConfig().getBoolean("modules.arrival.end-on-pvp", true)
                + ", void-blocked=" + plugin.getConfig().getBoolean("modules.arrival.block-void-damage", false)
                + ", absorption=" + plugin.getConfig().getInt("modules.arrival.absorption-level", 0));
        log.accept("   note   landing damage itself needs a client; see issue #11");
    }
}
