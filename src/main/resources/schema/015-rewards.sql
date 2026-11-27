-- G1/G2/G3 (#51, #50, #49): one row per player and reward key, so a key can only ever pay once.
CREATE TABLE IF NOT EXISTS hyzen_reward_claims (
    uuid       UUID          NOT NULL,
    reward     TEXT          NOT NULL,
    money      NUMERIC(18,2) NOT NULL DEFAULT 0,
    items      TEXT          NOT NULL DEFAULT '',
    claimed_at TIMESTAMPTZ   NOT NULL DEFAULT now(),

    PRIMARY KEY (uuid, reward),
    CONSTRAINT hyzen_reward_claims_money CHECK (money >= 0)
);

CREATE INDEX IF NOT EXISTS hyzen_reward_claims_time ON hyzen_reward_claims (claimed_at DESC);

CREATE TABLE IF NOT EXISTS hyzen_reward_streaks (
    uuid     UUID PRIMARY KEY,
    streak   INT  NOT NULL,
    best     INT  NOT NULL,
    last_day DATE NOT NULL,

    CONSTRAINT hyzen_reward_streaks_counts CHECK (streak > 0 AND best >= streak)
);
