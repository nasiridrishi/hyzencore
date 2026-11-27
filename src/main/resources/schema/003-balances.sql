-- Player balances, moved out of the document store so a money change can share a transaction with
-- the listing it pays for.
CREATE TABLE IF NOT EXISTS hyzen_balances (
    uuid       UUID          PRIMARY KEY,
    amount     NUMERIC(18,2) NOT NULL,
    updated_at TIMESTAMPTZ   NOT NULL DEFAULT now(),

    CONSTRAINT hyzen_balances_amount CHECK (amount >= 0 AND amount <= 1000000000000.00)
);

CREATE INDEX IF NOT EXISTS hyzen_balances_top ON hyzen_balances (amount DESC);

-- Updated in place on every money change, so dead tuples accrue far faster than the 20% default
-- expects. Same reasoning as auction_listings in 002.
ALTER TABLE hyzen_balances SET (autovacuum_vacuum_scale_factor = 0.02, autovacuum_analyze_scale_factor = 0.01);

ANALYZE hyzen_balances;
