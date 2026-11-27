package com.hyzensmp.core.module;

import com.hyzensmp.core.HyzenCore;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;

/**
 * Registers modules in order and enables each unless config disables it. A module that fails to
 * enable is logged and skipped, so one broken feature never takes down the whole plugin.
 */
public final class ModuleManager {

    private final HyzenCore plugin;
    private final Map<String, Module> enabled = new LinkedHashMap<>();

    public ModuleManager(HyzenCore plugin) {
        this.plugin = plugin;
    }

    public void register(Module module) {
        String id = module.id();
        boolean on = plugin.getConfig().getBoolean("modules." + id + ".enabled", module.enabledByDefault());
        if (!on) {
            plugin.getLogger().info("Module '" + id + "' is disabled by config.");
            return;
        }
        try {
            module.onEnable(plugin);
            enabled.put(id, module);
            plugin.getLogger().info("Enabled module: " + id);
        } catch (Throwable t) {
            plugin.getLogger().log(Level.SEVERE, "Failed to enable module '" + id + "'", t);
        }
    }

    public void disableAll() {
        for (Module module : enabled.values()) {
            try {
                module.onDisable(plugin);
            } catch (Throwable t) {
                plugin.getLogger().log(Level.WARNING, "Error disabling module '" + module.id() + "'", t);
            }
        }
        enabled.clear();
    }

    public Set<String> enabledIds() {
        return Collections.unmodifiableSet(enabled.keySet());
    }

    /** The enabled module with this id, or null if it is not enabled. Lets a module reach another's service. */
    public Module get(String id) {
        return enabled.get(id);
    }
}
