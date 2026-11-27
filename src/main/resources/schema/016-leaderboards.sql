-- G4 (#48): leaderboards. Vanilla statistics stay the source of truth; these only remember them offline.
CREATE TABLE IF NOT EXISTS hyzen_lb_players (
    uuid    UUID        PRIMARY KEY,
    name    TEXT        NOT NULL,
    exempt  BOOLEAN     NOT NULL DEFAULT false,
    seen_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Money is not here: hyzen_balances already holds it.
CREATE TABLE IF NOT EXISTS hyzen_lb_stats (
    uuid       UUID        NOT NULL,
    stat       TEXT        NOT NULL,
    value      BIGINT      NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    PRIMARY KEY (uuid, stat),
    CONSTRAINT hyzen_lb_stats_stat CHECK (stat IN ('kills', 'mob_kills', 'playtime'))
);

CREATE TABLE IF NOT EXISTS hyzen_lb_periods (
    period     TEXT        PRIMARY KEY,
    period_key TEXT        NOT NULL,
    started_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT hyzen_lb_periods_period CHECK (period IN ('daily', 'weekly', 'monthly'))
);

-- A missing row means 0 (money: the starting balance), which is what a player new this period had.
CREATE TABLE IF NOT EXISTS hyzen_lb_baselines (
    period TEXT          NOT NULL,
    stat   TEXT          NOT NULL,
    uuid   UUID          NOT NULL,
    value  NUMERIC(20,2) NOT NULL,

    PRIMARY KEY (period, stat, uuid)
);

CREATE TABLE IF NOT EXISTS hyzen_lb_results (
    id         BIGSERIAL     PRIMARY KEY,
    period     TEXT          NOT NULL,
    period_key TEXT          NOT NULL,
    stat       TEXT          NOT NULL,
    rank       INT           NOT NULL,
    uuid       UUID          NOT NULL,
    name       TEXT,
    value      NUMERIC(20,2) NOT NULL,
    forced     BOOLEAN       NOT NULL DEFAULT false,
    ended_at   TIMESTAMPTZ   NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS hyzen_lb_results_period ON hyzen_lb_results (period, ended_at DESC);
