package com.hyzensmp.core.module.monitor;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.util.DiscordWebhook;
import com.hyzensmp.core.util.Messages;
import com.hyzensmp.core.util.Schedulers;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.MemoryConfiguration;
import org.bukkit.entity.Player;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Tick health ({@code G14}): a short TPS/MSPT history for {@code /perf}, and one staff alert per slow spell. */
public final class MonitorModule implements Module {

    public static final String PERF = "hyzen.staff.perf";
    public static final String ALERTS = "hyzen.staff.alerts";

    private static final int HISTORY_SECONDS = 900;
    private static final int LAG_TEST_MAX_MSPT = 500;
    private static final int LAG_TEST_MAX_SECONDS = 120;

    private final double[] tpsHistory = new double[HISTORY_SECONDS];
    private final double[] peakHistory = new double[HISTORY_SECONDS];
    private int next;
    private int filled;
    private long lastSampleNanos;
    private int lastSampleTick;

    private long slowSince;
    private long fineSince;
    private long lastAlert;
    private boolean alerting;

    private HyzenCore plugin;
    private DiscordWebhook webhook;
    private RestartCountdown restarts;
    private volatile ScheduledTask lagTest;

    @Override
    public String id() {
        return "monitor";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        this.webhook = DiscordWebhook.of(plugin, section().getString("discord-webhook", ""),
                "modules.monitor.discord-webhook", "Ops", 2_500L);
        this.restarts = new RestartCountdown(plugin);
        new PerfCommand(plugin, this).register("perf");
        Schedulers.globalTimer(plugin, this::sample, 20L, 20L);
        plugin.getLogger().info("Tick monitor on" + (webhook == null ? " (no Discord webhook)." : ", with Discord."));
    }

    @Override
    public void onDisable(HyzenCore plugin) {
        stopLagTest();
        if (restarts != null) {
            restarts.cancelQuietly();
        }
    }

    public RestartCountdown restarts() {
        return restarts;
    }

    /** Read live, so {@code /hyzencore reload} retunes the alert without a restart. */
    private ConfigurationSection section() {
        ConfigurationSection section = plugin.getConfig().getConfigurationSection("modules.monitor");
        return section != null ? section : new MemoryConfiguration();
    }

    // --- sampling ---

    private void sample() {
        long now = System.nanoTime();
        int tick = plugin.getServer().getCurrentTick();
        if (lastSampleNanos != 0L && now > lastSampleNanos) {
            double seconds = (now - lastSampleNanos) / 1e9;
            tpsHistory[next] = Math.min(20.0, (tick - lastSampleTick) / seconds);
            peakHistory[next] = peakMspt();
            next = (next + 1) % HISTORY_SECONDS;
            filled = Math.min(HISTORY_SECONDS, filled + 1);
        }
        lastSampleNanos = now;
        lastSampleTick = tick;
        checkAlert(System.currentTimeMillis());
    }

    /** Average over the last {@code seconds} samples, or 20 before there are any. */
    double recentTps(int seconds) {
        int count = Math.min(seconds, filled);
        if (count == 0) {
            return 20.0;
        }
        double sum = 0;
        for (int i = 1; i <= count; i++) {
            sum += tpsHistory[(next - i + HISTORY_SECONDS) % HISTORY_SECONDS];
        }
        return sum / count;
    }

    /** Slowest single tick seen in the last {@code seconds} samples. */
    double recentPeakMspt(int seconds) {
        int count = Math.min(seconds, filled);
        double peak = peakMspt();
        for (int i = 1; i <= count; i++) {
            peak = Math.max(peak, peakHistory[(next - i + HISTORY_SECONDS) % HISTORY_SECONDS]);
        }
        return peak;
    }

    /** Slowest of Paper's last 100 ticks. */
    double peakMspt() {
        long peak = 0;
        for (long nanos : plugin.getServer().getTickTimes()) {
            peak = Math.max(peak, nanos);
        }
        return peak / 1e6;
    }

    double averageMspt() {
        return plugin.getServer().getAverageTickTime();
    }

    // --- alerting ---

    private void checkAlert(long now) {
        ConfigurationSection config = section();
        double limit = config.getDouble("alert-mspt", 50.0);
        long sustain = Math.max(1L, config.getLong("alert-after-seconds", 30L)) * 1000L;
        long cooldown = Math.max(0L, config.getLong("alert-cooldown-minutes", 10L)) * 60_000L;
        double mspt = averageMspt();
        if (mspt > limit) {
            fineSince = 0L;
            if (slowSince == 0L) {
                slowSince = now;
            }
            if (now - slowSince >= sustain && (lastAlert == 0L || now - lastAlert >= cooldown)) {
                lastAlert = now;
                alerting = true;
                alert(mspt, limit, (now - slowSince) / 1000L);
            }
            return;
        }
        slowSince = 0L;
        if (!alerting) {
            return;
        }
        if (fineSince == 0L) {
            fineSince = now;
        }
        // Recovery needs the same calm spell as the alert needed lag, or a stutter would flap.
        if (now - fineSince >= sustain) {
            alerting = false;
            fineSince = 0L;
            recovered(mspt);
        }
    }

    private void alert(double mspt, double limit, long seconds) {
        String tps = format(recentTps(5));
        toStaff("perf-alert",
                Messages.placeholder("mspt", format(mspt)),
                Messages.placeholder("limit", format(limit)),
                Messages.placeholder("seconds", String.valueOf(seconds)),
                Messages.placeholder("tps", tps));
        plugin.getLogger().warning("Ticks are slow: " + format(mspt) + " ms average (limit " + format(limit)
                + ") for " + seconds + "s, TPS " + tps + ".");
        if (webhook != null) {
            webhook.post("Hyzen SMP is lagging: ticks take " + format(mspt) + " ms (limit " + format(limit) + ") for "
                    + seconds + "s, TPS " + tps + ", " + plugin.getServer().getOnlinePlayers().size() + " online.");
        }
    }

    private void recovered(double mspt) {
        String tps = format(recentTps(5));
        toStaff("perf-recovered", Messages.placeholder("mspt", format(mspt)), Messages.placeholder("tps", tps));
        plugin.getLogger().info("Ticks are back to normal: " + format(mspt) + " ms average, TPS " + tps + ".");
        if (webhook != null) {
            webhook.post("Hyzen SMP is back to normal: ticks take " + format(mspt) + " ms, TPS " + tps + ".");
        }
    }

    private void toStaff(String key, TagResolver... resolvers) {
        for (Player online : plugin.getServer().getOnlinePlayers()) {
            if (online.hasPermission(ALERTS)) {
                plugin.messages().send(online, key, resolvers);
            }
        }
    }

    // --- lag test ---

    boolean lagTestAllowed() {
        return section().getBoolean("lag-test", false);
    }

    /** Holds the tick thread for {@code mspt} ms each tick, so the alert can be proven end to end. */
    void startLagTest(int mspt, int seconds) {
        stopLagTest();
        long sleep = Math.clamp(mspt, 1, LAG_TEST_MAX_MSPT);
        long until = System.currentTimeMillis() + Math.clamp(seconds, 1, LAG_TEST_MAX_SECONDS) * 1000L;
        plugin.getLogger().warning("Lag test: holding every tick for " + sleep + " ms for " + seconds + "s.");
        lagTest = plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin, task -> {
            if (System.currentTimeMillis() >= until) {
                task.cancel();
                plugin.getLogger().info("Lag test finished.");
                return;
            }
            try {
                TimeUnit.MILLISECONDS.sleep(sleep);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }, 1L, 1L);
    }

    boolean stopLagTest() {
        ScheduledTask running = lagTest;
        lagTest = null;
        if (running == null || running.isCancelled()) {
            return false;
        }
        running.cancel();
        return true;
    }

    static int lagTestMaxMspt() {
        return LAG_TEST_MAX_MSPT;
    }

    static int lagTestMaxSeconds() {
        return LAG_TEST_MAX_SECONDS;
    }

    static String format(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }
}
