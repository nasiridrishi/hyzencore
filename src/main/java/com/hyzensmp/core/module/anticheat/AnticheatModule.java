package com.hyzensmp.core.module.anticheat;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.Module;
import com.hyzensmp.core.util.Messages;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;

import java.util.UUID;

/** Staff anti-cheat tools: {@code /sus} (S2), auto-totem alerts (S1b) and {@code /totempop} (S5). */
public final class AnticheatModule implements Module {

    static final String SOURCE = "HyzenCore";
    static final String GRIM_SOURCE = "GrimAC";
    static final String ALERTS = "hyzen.staff.alerts";
    static final String MANAGE = "hyzen.staff.sus.manage";

    private HyzenCore plugin;
    private FlagLog log;
    private TotemWatcher totems;
    private Runnable unsubscribeGrim = () -> { };

    @Override
    public String id() {
        return "anticheat";
    }

    @Override
    public void onEnable(HyzenCore plugin) {
        this.plugin = plugin;
        ConfigurationSection config = plugin.getConfig().getConfigurationSection("modules.anticheat");
        int retentionDays = config == null ? 30 : config.getInt("retention-days", 30);
        long flushSeconds = config == null ? 5 : config.getLong("flush-seconds", 5);

        FlagRepository repository = plugin.database() == null ? null : new FlagRepository(plugin.database());
        if (repository == null) {
            plugin.getLogger().warning("Anticheat: /sus keeps flags in memory only; storage.type: postgres keeps them across restarts.");
        }
        this.log = new FlagLog(plugin, repository, retentionDays, flushSeconds);
        log.start();

        this.totems = new TotemWatcher(plugin, this, TotemWatcher.Settings.from(config));
        plugin.getServer().getPluginManager().registerEvents(totems, plugin);
        totems.start();

        new SusCommand(plugin, this).register("sus");
        new TotemPopCommand(plugin, this).register("totempop");

        if (plugin.getServer().getPluginManager().getPlugin("GrimAC") == null) {
            plugin.getLogger().info("Anticheat: GrimAC is not installed, so /sus lists HyzenCore's own checks only.");
        } else {
            try {
                this.unsubscribeGrim = GrimFlags.subscribe(plugin, log);
            } catch (Throwable unusable) {
                plugin.getLogger().warning("Anticheat: GrimAC is installed but its API is unusable (" + unusable + ").");
            }
        }
    }

    @Override
    public void onDisable(HyzenCore plugin) {
        unsubscribeGrim.run();
        if (totems != null) {
            totems.shutdown();
        }
        if (log != null) {
            log.stop();
        }
    }

    FlagLog log() {
        return log;
    }

    TotemWatcher totems() {
        return totems;
    }

    void flagAutoTotem(UUID uuid, String name, TotemWatcher.Timing timing, String tester) {
        String detail = "re-totem in " + timing.describe() + (tester == null ? "" : " [/totempop by " + tester + "]");
        long count = log.record(uuid, name, SOURCE, TotemWatcher.CHECK, 0, detail);
        alert(name, TotemWatcher.CHECK, count, detail);
    }

    /** A Grim-style line to every holder of {@link #ALERTS}, and the console. */
    void alert(String player, String check, long count, String detail) {
        Component line = plugin.messages().render("anticheat-alert",
                Messages.placeholder("player", player),
                Messages.placeholder("check", check),
                Messages.placeholder("count", String.valueOf(count)),
                Messages.placeholder("detail", detail));
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (online.hasPermission(ALERTS)) {
                online.sendMessage(line);
            }
        }
        plugin.getLogger().info("[Anticheat] " + player + " failed " + check + " (x" + count + ") " + detail);
    }
}
