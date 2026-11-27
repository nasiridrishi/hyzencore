-- #69 / #59: bans, never deleted. A null staff is the console.
CREATE TABLE IF NOT EXISTS hyzen_bans (
    id             BIGSERIAL   PRIMARY KEY,
    banned         UUID        NOT NULL,
    banned_name    TEXT        NOT NULL,
    reason         TEXT        NOT NULL,
    staff          UUID,
    staff_name     TEXT        NOT NULL,
    issued_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at     TIMESTAMPTZ,
    lifted_at      TIMESTAMPTZ,
    lifted_by      UUID,
    lifted_by_name TEXT,
    lift_kind      TEXT,
    lift_reason    TEXT,

    CONSTRAINT hyzen_bans_reason  CHECK (char_length(reason) BETWEEN 1 AND 256),
    CONSTRAINT hyzen_bans_window  CHECK (expires_at IS NULL OR expires_at > issued_at),
    CONSTRAINT hyzen_bans_kind    CHECK (lift_kind IS NULL OR lift_kind IN ('MANUAL', 'ROLLBACK', 'REPLACED', 'EXPIRED')),
    CONSTRAINT hyzen_bans_lifted  CHECK ((lifted_at IS NULL) = (lift_kind IS NULL)
                                     AND (lifted_at IS NOT NULL OR (lifted_by IS NULL AND lifted_by_name IS NULL AND lift_reason IS NULL)))
);

-- An open row past expires_at is an expired ban; the next ban on that player closes it as EXPIRED.
CREATE UNIQUE INDEX IF NOT EXISTS hyzen_bans_one_open
    ON hyzen_bans (banned) WHERE lifted_at IS NULL;
CREATE INDEX IF NOT EXISTS hyzen_bans_history
    ON hyzen_bans (banned, issued_at DESC);
CREATE INDEX IF NOT EXISTS hyzen_bans_by_staff_open
    ON hyzen_bans (staff) WHERE lifted_at IS NULL;
