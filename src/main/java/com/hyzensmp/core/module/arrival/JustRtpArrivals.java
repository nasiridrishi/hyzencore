package com.hyzensmp.core.module.arrival;

import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.function.Consumer;

/** Subscribes to JustRTP's arrival event, covering the command, the GUI, first join and respawn. */
final class JustRtpArrivals {

    private static final String EVENT_CLASS = "eu.kotori.justRTP.events.PlayerPostRTPEvent";

    private JustRtpArrivals() {
    }

    static boolean install(Plugin plugin, Listener owner, Consumer<Player> onArrival) {
        // Never add JustRTP to softdepend: plugin.yml declares loadbefore on it, and both is circular.
        Plugin justRtp = plugin.getServer().getPluginManager().getPlugin("JustRTP");
        if (justRtp == null) {
            return false;
        }
        try {
            // Reflected, not compiled against: the jar is gitignored, so a file dependency breaks a
            // clean clone, and a stub shaded into our jar would bind to the wrong handler list.
            Class<? extends Event> event = Class.forName(EVENT_CLASS, false,
                    justRtp.getClass().getClassLoader()).asSubclass(Event.class);
            Method getPlayer = event.getMethod("getPlayer");

            plugin.getServer().getPluginManager().registerEvent(event, owner, EventPriority.MONITOR,
                    (listener, fired) -> {
                        if (!event.isInstance(fired)) {
                            return;
                        }
                        try {
                            if (getPlayer.invoke(fired) instanceof Player player) {
                                onArrival.accept(player);
                            }
                        } catch (ReflectiveOperationException broken) {
                            plugin.getLogger().warning("Could not read the JustRTP arrival event: " + broken);
                        }
                    }, plugin, false);
            return true;
        } catch (ClassNotFoundException | NoSuchMethodException | ClassCastException changed) {
            plugin.getLogger().warning("JustRTP is installed but " + EVENT_CLASS
                    + " is not what we expect (" + changed + "); it may have changed in a new version.");
            return false;
        }
    }
}
