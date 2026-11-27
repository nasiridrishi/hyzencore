package com.hyzensmp.core.module.scoreboard;

/** Where a player's scoreboard shows. Stored by name, so renaming a constant breaks saved choices. */
public enum ScoreboardPosition {

    SIDEBAR("Right side"),
    BOSSBAR("Top of the screen"),
    ACTIONBAR("Above the hotbar"),
    OFF("Hidden");

    private final String label;

    ScoreboardPosition(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    public ScoreboardPosition next() {
        return values()[(ordinal() + 1) % values().length];
    }

    public static ScoreboardPosition of(String stored) {
        for (ScoreboardPosition position : values()) {
            if (position.name().equalsIgnoreCase(stored)) {
                return position;
            }
        }
        return SIDEBAR;
    }
}
