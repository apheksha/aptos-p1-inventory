-- Inventory reservation and allocation schema.
-- All times come from the database clock (now()), never from a replica clock.

CREATE TABLE nodes (
    id    text PRIMARY KEY,
    kind  text NOT NULL CHECK (kind IN ('WAREHOUSE', 'STORE')),
    x_km  double precision NOT NULL,
    y_km  double precision NOT NULL
);

CREATE TABLE skus (
    sku          text PRIMARY KEY,
    price_minor  bigint NOT NULL CHECK (price_minor >= 0)
);

-- One row per (sku, node). available = on_hand - reserved - sold.
-- Online orders may only use units above safety_stock.
CREATE TABLE stock (
    sku           text    NOT NULL REFERENCES skus (sku),
    node_id       text    NOT NULL REFERENCES nodes (id),
    on_hand       integer NOT NULL CHECK (on_hand >= 0),
    safety_stock  integer NOT NULL DEFAULT 0 CHECK (safety_stock >= 0),
    reserved      integer NOT NULL DEFAULT 0 CHECK (reserved >= 0),
    sold          integer NOT NULL DEFAULT 0 CHECK (sold >= 0),
    PRIMARY KEY (sku, node_id),
    -- Last line of defence against oversell: even a buggy code path cannot
    -- commit a row that eats into safety stock.
    CONSTRAINT no_oversell CHECK (reserved + sold <= GREATEST(on_hand - safety_stock, 0))
);

-- HELD: cart hold that the sweeper expires. CHECKOUT: owned by the saga of an order.
-- CONSUMED: turned into shipments. RELEASED / EXPIRED: units returned to stock.
CREATE TABLE reservations (
    id          uuid PRIMARY KEY,
    status      text NOT NULL CHECK (status IN ('HELD', 'CHECKOUT', 'CONSUMED', 'RELEASED', 'EXPIRED')),
    ship_x_km   double precision NOT NULL,
    ship_y_km   double precision NOT NULL,
    expires_at  timestamptz NOT NULL,
    plan        text NOT NULL,             -- allocation explanation (JSON)
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX reservations_due ON reservations (expires_at) WHERE status = 'HELD';

-- The units a reservation holds, per node. These rows are the ledger behind stock.reserved.
CREATE TABLE reservation_lines (
    reservation_id  uuid    NOT NULL REFERENCES reservations (id),
    sku             text    NOT NULL,
    node_id         text    NOT NULL,
    qty             integer NOT NULL CHECK (qty > 0),
    PRIMARY KEY (reservation_id, sku, node_id),
    FOREIGN KEY (sku, node_id) REFERENCES stock (sku, node_id)
);

-- The checkout saga. Its status is the persisted saga state; lease_owner/lease_until
-- say which replica is driving it right now.
CREATE TABLE orders (
    id               uuid PRIMARY KEY,
    reservation_id   uuid   NOT NULL UNIQUE REFERENCES reservations (id),
    idempotency_key  text   NOT NULL UNIQUE,
    status           text   NOT NULL CHECK (status IN ('CREATED', 'PAYMENT_PENDING', 'PAYMENT_UNKNOWN', 'PAID',
                                                       'CONFIRMED', 'PAYMENT_DECLINED', 'PAYMENT_FAILED')),
    amount_minor     bigint NOT NULL CHECK (amount_minor >= 0),
    payment_token    text   NOT NULL,
    attempts         integer NOT NULL DEFAULT 0,
    lease_owner      text,
    lease_until      timestamptz NOT NULL DEFAULT now(),
    next_attempt_at  timestamptz NOT NULL DEFAULT now(),
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX orders_unfinished ON orders (next_attempt_at)
    WHERE status IN ('CREATED', 'PAYMENT_PENDING', 'PAYMENT_UNKNOWN', 'PAID');

-- Written only by the allocation step. These rows are the ledger behind stock.sold.
CREATE TABLE shipment_lines (
    order_id  uuid    NOT NULL REFERENCES orders (id),
    node_id   text    NOT NULL,
    sku       text    NOT NULL,
    qty       integer NOT NULL CHECK (qty > 0),
    PRIMARY KEY (order_id, node_id, sku)
);

-- Audit trail of saga transitions: which replica did what, and when.
CREATE TABLE order_events (
    id        bigserial PRIMARY KEY,
    order_id  uuid NOT NULL REFERENCES orders (id),
    status    text NOT NULL,
    replica   text NOT NULL,
    detail    text,
    at        timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX order_events_order ON order_events (order_id, id);

-- Idempotency-Key ledger. response_body is stored as text (not jsonb) so a replay
-- returns byte-identical JSON.
CREATE TABLE idempotency_keys (
    key            text PRIMARY KEY,
    request_hash   text NOT NULL,
    status         text NOT NULL CHECK (status IN ('IN_PROGRESS', 'COMPLETED')),
    order_id       uuid,
    response_code  integer,
    response_body  text,
    created_at     timestamptz NOT NULL DEFAULT now(),
    completed_at   timestamptz
);
