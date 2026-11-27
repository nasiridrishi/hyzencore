-- Auction house: listings with a status lifecycle, and a claims mailbox holding items and money.
-- Executed as one Statement in one transaction, so no CONCURRENTLY, no VACUUM, no $$ bodies.
CREATE TABLE IF NOT EXISTS auction_listings (
    id            BIGSERIAL     PRIMARY KEY,
    seller        UUID          NOT NULL,
    seller_name   TEXT          NOT NULL,
    item          BYTEA         NOT NULL,
    data_version  INT           NOT NULL,
    item_type     TEXT          NOT NULL,
    item_amount   INT           NOT NULL,
    display_name  TEXT,
    price         NUMERIC(18,2) NOT NULL,
    seller_payout NUMERIC(18,2) NOT NULL,
    status        TEXT          NOT NULL DEFAULT 'ACTIVE',
    created_at    TIMESTAMPTZ   NOT NULL DEFAULT now(),
    expires_at    TIMESTAMPTZ   NOT NULL,
    sold_at       TIMESTAMPTZ,
    cancelled_at  TIMESTAMPTZ,
    expired_at    TIMESTAMPTZ,
    buyer         UUID,
    buyer_name    TEXT,
    cancelled_by  UUID,

    CONSTRAINT auction_listings_price   CHECK (price >= 2.00 AND price <= 1000000000.00),
    CONSTRAINT auction_listings_payout  CHECK (seller_payout > 0 AND seller_payout <= price),
    CONSTRAINT auction_listings_amount  CHECK (item_amount > 0 AND item_amount <= 1024),
    CONSTRAINT auction_listings_name    CHECK (display_name IS NULL OR char_length(display_name) <= 256),
    CONSTRAINT auction_listings_window  CHECK (expires_at > created_at),

    -- Makes an inconsistent row unrepresentable, including from psql.
    CONSTRAINT auction_listings_lifecycle CHECK (
           (status = 'ACTIVE'    AND sold_at IS NULL     AND cancelled_at IS NULL     AND expired_at IS NULL     AND buyer IS NULL)
        OR (status = 'SOLD'      AND sold_at IS NOT NULL AND cancelled_at IS NULL     AND expired_at IS NULL     AND buyer IS NOT NULL)
        OR (status = 'CANCELLED' AND sold_at IS NULL     AND cancelled_at IS NOT NULL AND expired_at IS NULL     AND buyer IS NULL)
        OR (status = 'EXPIRED'   AND sold_at IS NULL     AND cancelled_at IS NULL     AND expired_at IS NOT NULL AND buyer IS NULL)
    )
);

-- The partial predicates below must appear as literals in every query too, or the planner
-- cannot match them and falls back to a sequential scan.
CREATE INDEX IF NOT EXISTS auction_listings_browse_price
    ON auction_listings (price, id) WHERE status = 'ACTIVE';
CREATE INDEX IF NOT EXISTS auction_listings_browse_new
    ON auction_listings (created_at DESC, id DESC) WHERE status = 'ACTIVE';
CREATE INDEX IF NOT EXISTS auction_listings_by_type
    ON auction_listings (item_type, price, id) WHERE status = 'ACTIVE';
CREATE INDEX IF NOT EXISTS auction_listings_seller_active
    ON auction_listings (seller, created_at DESC) WHERE status = 'ACTIVE';
CREATE INDEX IF NOT EXISTS auction_listings_expiry
    ON auction_listings (expires_at, id) WHERE status = 'ACTIVE';
CREATE INDEX IF NOT EXISTS auction_listings_seller_history
    ON auction_listings (seller, id DESC);
CREATE INDEX IF NOT EXISTS auction_listings_buyer
    ON auction_listings (buyer, id DESC) WHERE buyer IS NOT NULL;

-- Every row is updated exactly once, so dead tuples accrue at the listing rate and the 20% default
-- waits far too long once the table is large.
ALTER TABLE auction_listings SET (autovacuum_vacuum_scale_factor = 0.02, autovacuum_analyze_scale_factor = 0.01);

CREATE TABLE IF NOT EXISTS auction_claims (
    id           BIGSERIAL     PRIMARY KEY,
    owner        UUID          NOT NULL,
    owner_name   TEXT,
    kind         TEXT          NOT NULL,
    reason       TEXT          NOT NULL,
    listing_id   BIGINT        REFERENCES auction_listings (id),
    amount       NUMERIC(18,2),
    item         BYTEA,
    data_version INT,
    item_type    TEXT,
    item_amount  INT,
    display_name TEXT,
    created_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
    claimed_at   TIMESTAMPTZ,
    credited_at  TIMESTAMPTZ,

    CONSTRAINT auction_claims_kind    CHECK (kind IN ('MONEY', 'ITEM')),
    CONSTRAINT auction_claims_reason  CHECK (reason IN ('SALE_PROCEEDS', 'PURCHASE', 'EXPIRED', 'CANCELLED', 'REFUND', 'REDELIVERY', 'ADMIN')),
    CONSTRAINT auction_claims_money   CHECK ((kind = 'MONEY') = (amount IS NOT NULL)),
    CONSTRAINT auction_claims_item    CHECK ((kind = 'ITEM') = (item IS NOT NULL)),
    -- EconomyService.deposit rejects zero, so a zero-amount claim would be unpayable.
    CONSTRAINT auction_claims_amount  CHECK (amount IS NULL OR (amount > 0 AND amount <= 1000000000.00)),
    CONSTRAINT auction_claims_meta    CHECK ((item IS NULL) = (item_type IS NULL)
                                         AND (item IS NULL) = (item_amount IS NULL)
                                         AND (item IS NULL) = (data_version IS NULL)),
    CONSTRAINT auction_claims_credit  CHECK (credited_at IS NULL OR claimed_at IS NOT NULL)
);

-- The anti-duplication invariant: one payout per listing, one return per listing. A replayed sweep
-- or a retried sale takes a unique violation instead of minting a second claim.
CREATE UNIQUE INDEX IF NOT EXISTS auction_claims_once_per_listing_reason
    ON auction_claims (listing_id, reason) WHERE listing_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS auction_claims_inbox
    ON auction_claims (owner, id) WHERE claimed_at IS NULL;
CREATE INDEX IF NOT EXISTS auction_claims_owner_history
    ON auction_claims (owner, created_at DESC);
-- Drives the uncredited-money audit at enable.
CREATE INDEX IF NOT EXISTS auction_claims_uncredited
    ON auction_claims (claimed_at) WHERE kind = 'MONEY' AND credited_at IS NULL;

ALTER TABLE auction_claims SET (autovacuum_vacuum_scale_factor = 0.05);

ANALYZE auction_listings;
ANALYZE auction_claims;
