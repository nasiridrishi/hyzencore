package com.hyzensmp.core.module.monitor;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.util.Messages;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.time.Duration;
import java.util.Arrays;

/** Warns players before a planned restart. Never stops the server: {@code server/restart.sh} waits for its log line. */
public final class RestartCountdown {

    /** Seconds before the restart at which players are warned again. */
    private static final int[] MARKS = {1800, 900, 600, 300, 180, 120, 60, 30, 10, 5, 4, 3, 2, 1};
    private static final int MAX_MINUTES = 60;

    private final HyzenCore plugin;
    private ScheduledTask task;
    private long endMillis;
    private int lastMark;
    private String reason = "";

    RestartCountdown(HyzenCore plugin) {
        this.plugin = plugin;
    }

    /** {@code <minutes> [reason...]} or {@code cancel}; args exclude the subcommand itself. */
    public void handle(CommandSender sender, String[] args) {
        if (args.length == 1 && args[0].equalsIgnoreCase("cancel")) {
            if (task == null) {
                plugin.messages().send(sender, "restart-none");
                return;
            }
            stop();
            plugin.getServer().broadcast(plugin.messages().render("restart-cancelled"));
            plugin.getLogger().info("Restart countdown cancelled by " + sender.getName() + ".");
            return;
        }
        Integer minutes = args.length >= 1 ? parse(args[0]) : null;
        if (minutes == null || minutes < 1 || minutes > MAX_MINUTES) {
            plugin.messages().send(sender, "restart-usage", Messages.placeholder("max", String.valueOf(MAX_MINUTES)));
            return;
        }
        if (task != null) {
            plugin.messages().send(sender, "restart-already");
            return;
        }
        this.reason = args.length > 1 ? String.join(" ", Arrays.copyOfRange(args, 1, args.length)) : "";
        this.endMillis = System.currentTimeMillis() + minutes * 60_000L;
        this.lastMark = Integer.MAX_VALUE;
        plugin.getLogger().info("Restart countdown started by " + sender.getName() + ": " + minutes + " minute(s)"
                + (reason.isEmpty() ? "." : ", reason: " + reason));
        warn(minutes * 60);
        task = plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin, t -> tick(), 20L, 20L);
    }

    private void tick() {
        int left = (int) Math.ceil((endMillis - System.currentTimeMillis()) / 1000.0);
        if (left <= 0) {
            stop();
            plugin.getServer().broadcast(plugin.messages().render("restart-now"));
            // server/restart.sh waits for exactly this line.
            plugin.getLogger().info("Restart countdown finished.");
            return;
        }
        // Only the latest mark crossed: a lag spike skipping several must not print them all at once.
        int due = -1;
        for (int mark : MARKS) {
            if (mark >= left && mark < lastMark) {
                due = mark;
            }
        }
        if (due != -1) {
            warn(due);
        }
    }

    private void warn(int seconds) {
        lastMark = seconds;
        Component line = plugin.messages().render(reason.isEmpty() ? "restart-warning" : "restart-warning-reason",
                Messages.placeholder("time", spell(seconds)), Messages.placeholder("reason", reason));
        plugin.getServer().broadcast(line);
        if (seconds == 60 || seconds == 10) {
            Title title = Title.title(plugin.messages().render("restart-title", Messages.placeholder("time", spell(seconds))),
                    Component.empty(), Title.Times.times(Duration.ofMillis(250), Duration.ofSeconds(3), Duration.ofMillis(500)));
            for (Player online : plugin.getServer().getOnlinePlayers()) {
                online.showTitle(title);
            }
        }
    }

    private void stop() {
        if (task != null) {
            task.cancel();
            task = null;
        }
    }

    void cancelQuietly() {
        stop();
    }

    private static String spell(int seconds) {
        if (seconds >= 60 && seconds % 60 == 0) {
            int minutes = seconds / 60;
            return minutes + (minutes == 1 ? " minute" : " minutes");
        }
        return seconds + (seconds == 1 ? " second" : " seconds");
    }

    private static Integer parse(String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException notNumber) {
            return null;
        }
    }
}
