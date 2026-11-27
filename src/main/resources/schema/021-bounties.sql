-- S12 (#67): bounties. One row per placement; the pot on a player is the sum of their ACTIVE rows. Rows are never deleted.
CREATE TABLE IF NOT EXISTS hyzen_bounties (
    id           BIGSERIAL     PRIMARY KEY,
    target       UUID          NOT NULL,
    target_name  TEXT          NOT NULL,
    placer       UUID          NOT NULL,
    placer_name  TEXT          NOT NULL,
    amount       NUMERIC(18,2) NOT NULL,
    fee          NUMERIC(18,2) NOT NULL DEFAULT 0,
    status       TEXT          NOT NULL DEFAULT 'ACTIVE',
    placed_at    TIMESTAMPTZ   NOT NULL DEFAULT now(),
    ended_at     TIMESTAMPTZ,
    claimed_by   UUID,
    claimer_name TEXT,
    removed_by   TEXT,

    CONSTRAINT hyzen_bounties_amount  CHECK (amount > 0 AND amount <= 1000000000.00 AND fee >= 0),
    CONSTRAINT hyzen_bounties_self    CHECK (placer <> target),
    CONSTRAINT hyzen_bounties_status  CHECK (status IN ('ACTIVE', 'CLAIMED', 'REMOVED')),
    CONSTRAINT hyzen_bounties_ended   CHECK ((status = 'ACTIVE') = (ended_at IS NULL)),
    CONSTRAINT hyzen_bounties_claimed CHECK ((status = 'CLAIMED') = (claimed_by IS NOT NULL)),
    CONSTRAINT hyzen_bounties_removed CHECK ((status = 'REMOVED') = (removed_by IS NOT NULL))
);

CREATE INDEX IF NOT EXISTS hyzen_bounties_active ON hyzen_bounties (target) WHERE status = 'ACTIVE';
CREATE INDEX IF NOT EXISTS hyzen_bounties_placer ON hyzen_bounties (placer, placed_at DESC);

-- Every address a player joined from, so a bounty cannot be claimed by an alt that shares one with the target.
CREATE TABLE IF NOT EXISTS hyzen_player_ips (
    uuid      UUID        NOT NULL,
    ip        TEXT        NOT NULL,
    last_seen TIMESTAMPTZ NOT NULL DEFAULT now(),

    PRIMARY KEY (uuid, ip)
);

CREATE INDEX IF NOT EXISTS hyzen_player_ips_ip ON hyzen_player_ips (ip, last_seen);
