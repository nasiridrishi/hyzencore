-- Append-only forensics trail for the auction house. The only auction table that reaches millions:
-- listings stay in the tens of thousands, this is never deleted. Benchmarked at 5M rows in AH13.
CREATE TABLE IF NOT EXISTS hyzen_auction_log (
    id           BIGSERIAL     PRIMARY KEY,
    kind         TEXT          NOT NULL,
    actor        UUID          NOT NULL,
    counterparty UUID,
    listing_id   BIGINT,
    price        NUMERIC(18,2) NOT NULL,
    item_key     TEXT          NOT NULL,
    item_amount  INT           NOT NULL,
    created_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),

    CONSTRAINT hyzen_auction_log_kind CHECK (kind IN ('LISTED', 'SOLD', 'CANCELLED', 'EXPIRED')),
    -- Only a sale has two sides, so a counterparty on anything else means the writer is confused.
    CONSTRAINT hyzen_auction_log_sides CHECK ((kind = 'SOLD') = (counterparty IS NOT NULL))
);

-- Three indexes, each earning its place from an AH13 measurement. They cost 86% on top of the rows,
-- so a fourth needs a measured query behind it.
CREATE INDEX IF NOT EXISTS hyzen_auction_log_actor ON hyzen_auction_log (actor, created_at DESC);
CREATE INDEX IF NOT EXISTS hyzen_auction_log_item ON hyzen_auction_log (item_key, created_at DESC);
CREATE INDEX IF NOT EXISTS hyzen_auction_log_time ON hyzen_auction_log (created_at DESC);

-- Append-only, so no dead tuples from updates. The default analyze factor is still too lazy for a
-- table this write-heavy, and stale statistics are what push the planner off these indexes.
ALTER TABLE hyzen_auction_log SET (autovacuum_analyze_scale_factor = 0.02);

ANALYZE hyzen_auction_log;
