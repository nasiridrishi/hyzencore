-- Key-value documents backing the Storage interface (homes, tpa, spawn, economy).
-- Relational tables for the auction house arrive in a later migration.
CREATE TABLE IF NOT EXISTS documents (
    namespace  TEXT        NOT NULL,
    id         TEXT        NOT NULL,
    data       TEXT        NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (namespace, id)
);
