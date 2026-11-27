-- S16 (#65): crate keys and cosmetics. Only a paid key refunds a duplicate, out of paid_total, so refunds never exceed what was paid.
CREATE TABLE IF NOT EXISTS hyzen_crate_keys (
    uuid       UUID          PRIMARY KEY,
    paid_keys  INT           NOT NULL DEFAULT 0,
    free_keys  INT           NOT NULL DEFAULT 0,
    paid_total NUMERIC(18,2) NOT NULL DEFAULT 0,

    CONSTRAINT hyzen_crate_keys_counts CHECK (paid_keys >= 0 AND free_keys >= 0 AND paid_total >= 0),
    CONSTRAINT hyzen_crate_keys_paid   CHECK (paid_keys > 0 OR paid_total = 0)
);

CREATE TABLE IF NOT EXISTS hyzen_cosmetics (
    uuid        UUID        NOT NULL,
    cosmetic    TEXT        NOT NULL,
    obtained_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    PRIMARY KEY (uuid, cosmetic)
);

-- ref is unique so a grant resent by votes or the store is refused, not counted twice.
CREATE TABLE IF NOT EXISTS hyzen_crate_log (
    id        BIGSERIAL     PRIMARY KEY,
    uuid      UUID          NOT NULL,
    action    TEXT          NOT NULL,
    keys      INT           NOT NULL,
    paid      BOOLEAN       NOT NULL,
    amount    NUMERIC(18,2) NOT NULL DEFAULT 0,
    cosmetic  TEXT,
    duplicate BOOLEAN       NOT NULL DEFAULT false,
    actor     TEXT,
    ref       TEXT          UNIQUE,
    at        TIMESTAMPTZ   NOT NULL DEFAULT now(),

    CONSTRAINT hyzen_crate_log_action CHECK (action IN ('BUY', 'GIVE', 'OPEN', 'REFUND')),
    CONSTRAINT hyzen_crate_log_keys   CHECK (keys > 0 AND amount >= 0),
    CONSTRAINT hyzen_crate_log_open   CHECK ((action = 'OPEN') = (cosmetic IS NOT NULL))
);

CREATE INDEX IF NOT EXISTS hyzen_crate_log_player ON hyzen_crate_log (uuid, at DESC);
