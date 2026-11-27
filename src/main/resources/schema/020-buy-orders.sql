-- AH19 (#6): buy orders. While ACTIVE an order holds unit_price * (total_amount - amount_delivered) of the buyer's money.
CREATE TABLE IF NOT EXISTS hyzen_buy_orders (
    id               BIGSERIAL     PRIMARY KEY,
    buyer            UUID          NOT NULL,
    buyer_name       TEXT          NOT NULL,
    item_type        TEXT          NOT NULL,
    match_key        TEXT          NOT NULL,
    template         BYTEA         NOT NULL,
    unit_price       NUMERIC(18,2) NOT NULL,
    total_amount     INT           NOT NULL,
    amount_delivered INT           NOT NULL DEFAULT 0,
    status           TEXT          NOT NULL DEFAULT 'ACTIVE',
    created_at       TIMESTAMPTZ   NOT NULL DEFAULT now(),
    expires_at       TIMESTAMPTZ   NOT NULL,
    ended_at         TIMESTAMPTZ,
    refunded         NUMERIC(18,2),

    CONSTRAINT hyzen_buy_orders_status   CHECK (status IN ('ACTIVE', 'FILLED', 'CANCELLED', 'EXPIRED')),
    CONSTRAINT hyzen_buy_orders_price    CHECK (unit_price >= 0.01 AND unit_price * total_amount <= 1000000000.00),
    CONSTRAINT hyzen_buy_orders_amount   CHECK (total_amount > 0 AND total_amount <= 100000
                                            AND amount_delivered >= 0 AND amount_delivered <= total_amount),
    CONSTRAINT hyzen_buy_orders_ended    CHECK ((status = 'ACTIVE') = (ended_at IS NULL)),
    CONSTRAINT hyzen_buy_orders_filled   CHECK ((status = 'FILLED') = (amount_delivered = total_amount)),
    CONSTRAINT hyzen_buy_orders_refunded CHECK ((refunded IS NOT NULL) = (status IN ('CANCELLED', 'EXPIRED')))
);

CREATE INDEX IF NOT EXISTS hyzen_buy_orders_browse
    ON hyzen_buy_orders (unit_price DESC, id) WHERE status = 'ACTIVE';
CREATE INDEX IF NOT EXISTS hyzen_buy_orders_expiry
    ON hyzen_buy_orders (expires_at, id) WHERE status = 'ACTIVE';
CREATE INDEX IF NOT EXISTS hyzen_buy_orders_buyer
    ON hyzen_buy_orders (buyer, created_at DESC);
CREATE INDEX IF NOT EXISTS hyzen_buy_orders_ended
    ON hyzen_buy_orders (ended_at) WHERE status <> 'ACTIVE';

-- Orders are deleted 7 days after they end, so the fills are the lasting trail.
CREATE TABLE IF NOT EXISTS hyzen_buy_order_fills (
    id        BIGSERIAL     PRIMARY KEY,
    order_id  BIGINT        NOT NULL,
    seller    UUID          NOT NULL,
    buyer     UUID          NOT NULL,
    item_type TEXT          NOT NULL,
    amount    INT           NOT NULL,
    paid      NUMERIC(18,2) NOT NULL,
    filled_at TIMESTAMPTZ   NOT NULL DEFAULT now(),

    CONSTRAINT hyzen_buy_order_fills_amounts CHECK (amount > 0 AND paid > 0)
);

CREATE INDEX IF NOT EXISTS hyzen_buy_order_fills_seller ON hyzen_buy_order_fills (seller, filled_at DESC);
CREATE INDEX IF NOT EXISTS hyzen_buy_order_fills_order ON hyzen_buy_order_fills (order_id);

ALTER TABLE auction_claims ADD COLUMN IF NOT EXISTS order_id BIGINT;
ALTER TABLE auction_claims DROP CONSTRAINT IF EXISTS auction_claims_reason;
ALTER TABLE auction_claims ADD CONSTRAINT auction_claims_reason
    CHECK (reason IN ('SALE_PROCEEDS', 'PURCHASE', 'EXPIRED', 'CANCELLED', 'REFUND', 'REDELIVERY', 'ADMIN', 'ORDER'));
