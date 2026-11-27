-- Staff removal needs to record who did it, which is a second party on a row that is not a sale.
-- The AH10 check allowed a counterparty only on SOLD, so it is widened rather than dropped.
ALTER TABLE hyzen_auction_log DROP CONSTRAINT IF EXISTS hyzen_auction_log_kind;
ALTER TABLE hyzen_auction_log DROP CONSTRAINT IF EXISTS hyzen_auction_log_sides;

ALTER TABLE hyzen_auction_log ADD CONSTRAINT hyzen_auction_log_kind
    CHECK (kind IN ('LISTED', 'SOLD', 'CANCELLED', 'EXPIRED', 'REMOVED'));
ALTER TABLE hyzen_auction_log ADD CONSTRAINT hyzen_auction_log_sides
    CHECK ((kind IN ('SOLD', 'REMOVED')) = (counterparty IS NOT NULL));
