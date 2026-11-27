-- #62 (S2): evidence behind /sus. One row per player and check per flush window, so a check that
-- flags every tick costs one row every few seconds instead of twenty a second.
CREATE TABLE IF NOT EXISTS anticheat_flags (
    id         BIGSERIAL        PRIMARY KEY,
    uuid       UUID             NOT NULL,
    name       TEXT             NOT NULL,
    source     TEXT             NOT NULL,
    check_name TEXT             NOT NULL,
    flags      INTEGER          NOT NULL CHECK (flags > 0),
    vl         DOUBLE PRECISION NOT NULL DEFAULT 0,
    detail     TEXT             NOT NULL DEFAULT '',
    first_at   TIMESTAMPTZ      NOT NULL,
    last_at    TIMESTAMPTZ      NOT NULL
);
CREATE INDEX IF NOT EXISTS anticheat_flags_player ON anticheat_flags (uuid, last_at DESC);
CREATE INDEX IF NOT EXISTS anticheat_flags_age ON anticheat_flags (last_at);
