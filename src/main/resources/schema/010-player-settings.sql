-- #74: per-player preferences (/settings toggles, and AH17's FastBuy and sort order), one row per key.
CREATE TABLE IF NOT EXISTS hyzen_player_settings (
    uuid       UUID        NOT NULL,
    key        TEXT        NOT NULL,
    value      TEXT        NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (uuid, key)
);
