-- HC1-HC3 (#163, #164, #165): Hyzen Coins, a second currency in whole coins. Earned by playing, never sold.
CREATE TABLE IF NOT EXISTS hyzen_coins (
    uuid       UUID        PRIMARY KEY,
    amount     BIGINT      NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT hyzen_coins_amount CHECK (amount >= 0)
);

CREATE INDEX IF NOT EXISTS hyzen_coins_top ON hyzen_coins (amount DESC);

-- Append-only: every earn, purchase and admin change, with the balance it left. Nothing updates or deletes rows.
CREATE TABLE IF NOT EXISTS hyzen_coin_log (
    id       BIGSERIAL   PRIMARY KEY,
    uuid     UUID        NOT NULL,
    delta    BIGINT      NOT NULL,
    balance  BIGINT      NOT NULL,
    reason   TEXT        NOT NULL,
    detail   TEXT        NOT NULL DEFAULT '',
    item     TEXT,
    quantity INT,
    actor    TEXT,
    at       TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT hyzen_coin_log_reason CHECK (reason IN ('EARN', 'BUY', 'GIVE', 'TAKE', 'SET')),
    CONSTRAINT hyzen_coin_log_balance CHECK (balance >= 0),
    CONSTRAINT hyzen_coin_log_item CHECK ((reason = 'BUY') = (item IS NOT NULL))
);

CREATE INDEX IF NOT EXISTS hyzen_coin_log_player ON hyzen_coin_log (uuid, id DESC);
CREATE INDEX IF NOT EXISTS hyzen_coin_log_time ON hyzen_coin_log (at DESC);
CREATE INDEX IF NOT EXISTS hyzen_coin_log_buys ON hyzen_coin_log (item, at) WHERE reason = 'BUY';

-- The part-earned next coin, so a relog or restart does not reset the timer.
CREATE TABLE IF NOT EXISTS hyzen_coin_progress (
    uuid       UUID             PRIMARY KEY,
    progress   DOUBLE PRECISION NOT NULL,
    updated_at TIMESTAMPTZ      NOT NULL DEFAULT now(),

    CONSTRAINT hyzen_coin_progress_range CHECK (progress >= 0)
);
