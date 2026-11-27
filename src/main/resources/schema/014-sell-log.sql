-- S17 (#54): every sale to the server, one row per material; rows of one sale share sale_id.
CREATE SEQUENCE IF NOT EXISTS hyzen_sell_sale_id;

CREATE TABLE IF NOT EXISTS hyzen_sell_log (
    id         BIGSERIAL     PRIMARY KEY,
    sale_id    BIGINT        NOT NULL,
    uuid       UUID          NOT NULL,
    material   TEXT          NOT NULL,
    quantity   INT           NOT NULL,
    unit_price NUMERIC(18,2) NOT NULL,
    total      NUMERIC(18,2) NOT NULL,
    source     TEXT          NOT NULL,
    sold_at    TIMESTAMPTZ   NOT NULL DEFAULT now(),

    CONSTRAINT hyzen_sell_log_source CHECK (source IN ('GUI', 'HAND', 'SELLALL', 'SHOP')),
    CONSTRAINT hyzen_sell_log_amounts CHECK (quantity > 0 AND unit_price > 0 AND total = unit_price * quantity)
);

CREATE INDEX IF NOT EXISTS hyzen_sell_log_player ON hyzen_sell_log (uuid, sale_id DESC);
CREATE INDEX IF NOT EXISTS hyzen_sell_log_time ON hyzen_sell_log (sold_at DESC);
