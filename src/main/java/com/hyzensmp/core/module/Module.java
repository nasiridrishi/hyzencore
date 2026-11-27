package com.hyzensmp.core.module;

import com.hyzensmp.core.HyzenCore;

/**
 * A gameplay feature (spawn, homes, TPA, ...). Each module is independently toggleable via
 * {@code modules.<id>.enabled} in config. Modules share one plugin instance and its services,
 * which is why the combat tag can gate teleports with a plain method call rather than fragile
 * cross-plugin event interception.
 */
public interface Module {

    /** Stable id, matching the {@code modules.<id>} config key. */
    String id();

    /** Whether the module is on when config says nothing. */
    default boolean enabledByDefault() {
        return true;
    }

    /** Register commands, listeners and services. Throwing here disables only this module. */
    void onEnable(HyzenCore plugin) throws Exception;

    /** Release resources on shutdown or reload. */
    default void onDisable(HyzenCore plugin) {
    }
}
