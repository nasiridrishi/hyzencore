-- S44 / S45 (#160, #161): mutes and chat filter warnings, never deleted. A null staff is the console or the filter.
CREATE TABLE IF NOT EXISTS hyzen_mutes (
    id             BIGSERIAL   PRIMARY KEY,
    muted          UUID        NOT NULL,
    muted_name     TEXT        NOT NULL,
    reason         TEXT        NOT NULL,
    staff          UUID,
    staff_name     TEXT        NOT NULL,
    automatic      BOOLEAN     NOT NULL DEFAULT false,
    issued_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at     TIMESTAMPTZ NOT NULL,
    lifted_at      TIMESTAMPTZ,
    lifted_by      UUID,
    lifted_by_name TEXT,
    lift_kind      TEXT,
    lift_reason    TEXT,

    CONSTRAINT hyzen_mutes_reason CHECK (char_length(reason) BETWEEN 1 AND 256),
    CONSTRAINT hyzen_mutes_window CHECK (expires_at > issued_at),
    CONSTRAINT hyzen_mutes_kind   CHECK (lift_kind IS NULL OR lift_kind IN ('MANUAL', 'REPLACED', 'EXPIRED')),
    CONSTRAINT hyzen_mutes_lifted CHECK ((lifted_at IS NULL) = (lift_kind IS NULL)
                                      AND (lifted_at IS NOT NULL OR (lifted_by IS NULL AND lifted_by_name IS NULL AND lift_reason IS NULL)))
);

-- An open row past expires_at is an expired mute; the next mute on that player closes it as EXPIRED.
CREATE UNIQUE INDEX IF NOT EXISTS hyzen_mutes_one_open
    ON hyzen_mutes (muted) WHERE lifted_at IS NULL;
CREATE INDEX IF NOT EXISTS hyzen_mutes_history
    ON hyzen_mutes (muted, issued_at DESC);

-- A warning counts toward an automatic mute until it decays or a mute (mute_id) uses it up.
CREATE TABLE IF NOT EXISTS hyzen_chat_warnings (
    id          BIGSERIAL   PRIMARY KEY,
    player      UUID        NOT NULL,
    player_name TEXT        NOT NULL,
    source      TEXT        NOT NULL,
    word        TEXT        NOT NULL,
    content     TEXT        NOT NULL,
    issued_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    mute_id     BIGINT      REFERENCES hyzen_mutes (id),

    CONSTRAINT hyzen_chat_warnings_source  CHECK (source IN ('CHAT', 'MSG', 'COMMAND', 'AUCTION', 'SIGN')),
    CONSTRAINT hyzen_chat_warnings_content CHECK (char_length(content) <= 512)
);

CREATE INDEX IF NOT EXISTS hyzen_chat_warnings_history
    ON hyzen_chat_warnings (player, issued_at DESC);
