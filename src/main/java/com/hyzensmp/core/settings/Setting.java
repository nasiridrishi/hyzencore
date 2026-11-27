package com.hyzensmp.core.settings;

/** A per-player preference. The key is what is stored, so renaming a constant is safe and renaming a key is not. */
public enum Setting {

    TPA("tpa", "true"),
    TPAHERE("tpahere", "true"),
    PUBLIC_CHAT("public-chat", "true"),
    PAYMENTS("payments", "true"),
    MESSAGES("messages", "true"),
    AH_FASTBUY("ah-fastbuy", "false"),
    AH_SORT("ah-sort", "PRICE_ASC"),
    SCOREBOARD("scoreboard-position", "SIDEBAR"),
    VANISH("staff-vanish", "false"),
    STAFF_CHAT("staff-chat-toggle", "false"),
    STAFF_MODE_RESTORE("staff-mode-restore", ""),
    COSMETIC_TAG("cosmetic-tag", ""),
    COSMETIC_TRAIL("cosmetic-trail", "");

    private final String key;
    private final String fallback;

    Setting(String key, String fallback) {
        this.key = key;
        this.fallback = fallback;
    }

    public String key() {
        return key;
    }

    public String fallback() {
        return fallback;
    }
}
