-- G9 (#43): friends and clans. Parties live in memory only.
CREATE TABLE IF NOT EXISTS hyzen_players (
    uuid    UUID        PRIMARY KEY,
    name    TEXT        NOT NULL,
    seen_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS hyzen_players_name ON hyzen_players (lower(name), seen_at DESC);

INSERT INTO hyzen_players (uuid, name, seen_at)
SELECT uuid, name, seen_at FROM hyzen_lb_players
ON CONFLICT (uuid) DO NOTHING;

-- Two rows per friendship, one per direction, so "who are X's friends" is one index scan.
CREATE TABLE IF NOT EXISTS hyzen_friends (
    player UUID        NOT NULL,
    friend UUID        NOT NULL,
    since  TIMESTAMPTZ NOT NULL DEFAULT now(),

    PRIMARY KEY (player, friend),
    CONSTRAINT hyzen_friends_self CHECK (player <> friend)
);

CREATE TABLE IF NOT EXISTS hyzen_friend_requests (
    sender  UUID        NOT NULL,
    target  UUID        NOT NULL,
    sent_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    PRIMARY KEY (sender, target),
    CONSTRAINT hyzen_friend_requests_self CHECK (sender <> target)
);

CREATE INDEX IF NOT EXISTS hyzen_friend_requests_target ON hyzen_friend_requests (target, sent_at DESC);

CREATE TABLE IF NOT EXISTS hyzen_clans (
    id         BIGSERIAL     PRIMARY KEY,
    name       TEXT          NOT NULL,
    tag        TEXT          NOT NULL,
    owner      UUID          NOT NULL,
    cost       NUMERIC(18,2) NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ   NOT NULL DEFAULT now(),

    CONSTRAINT hyzen_clans_owner UNIQUE (owner),
    CONSTRAINT hyzen_clans_name_format CHECK (name ~ '^[A-Za-z0-9_]{3,16}$'),
    CONSTRAINT hyzen_clans_tag_format  CHECK (tag ~ '^[A-Za-z]{2,5}$')
);

CREATE UNIQUE INDEX IF NOT EXISTS hyzen_clans_name ON hyzen_clans (lower(name));
CREATE UNIQUE INDEX IF NOT EXISTS hyzen_clans_tag ON hyzen_clans (lower(tag));

-- The owner has a row too. One clan per player, enforced by the key.
CREATE TABLE IF NOT EXISTS hyzen_clan_members (
    uuid      UUID        PRIMARY KEY,
    clan_id   BIGINT      NOT NULL REFERENCES hyzen_clans (id) ON DELETE CASCADE,
    joined_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS hyzen_clan_members_clan ON hyzen_clan_members (clan_id);
