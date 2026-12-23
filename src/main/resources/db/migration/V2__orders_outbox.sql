-- Slice 4: checkout saga and transactional outbox.

-- Price in paise (integer money; never floating point). ₹9,999.00 by default.
ALTER TABLE inventory ADD COLUMN price_paise BIGINT NOT NULL DEFAULT 999900 CHECK (price_paise >= 0);

-- One order per reservation: a retried or double-clicked checkout reuses it instead of charging twice.
CREATE TABLE orders (
    id              UUID         PRIMARY KEY,
    reservation_id  UUID         NOT NULL UNIQUE REFERENCES reservations (id),
    payment_ref     VARCHAR(64)  NOT NULL UNIQUE,     -- idempotency key sent to the payment provider
    amount_paise    BIGINT       NOT NULL CHECK (amount_paise >= 0),
    status          VARCHAR(20)  NOT NULL CHECK (status IN
                        ('PAYMENT_PENDING', 'PAID', 'FAILED', 'REFUND_REQUIRED', 'REFUNDED')),
    attempts        INT          NOT NULL DEFAULT 0,
    last_error      TEXT,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- Recovery only scans orders that still need work.
CREATE INDEX idx_orders_unsettled ON orders (updated_at) WHERE status IN ('PAYMENT_PENDING', 'REFUND_REQUIRED');

-- Events are written in the same transaction as the order change, then relayed. Never lost, never phantom.
CREATE TABLE outbox_events (
    id            UUID         PRIMARY KEY,
    aggregate_id  UUID         NOT NULL,
    type          VARCHAR(64)  NOT NULL,
    payload       TEXT         NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at  TIMESTAMPTZ
);

CREATE INDEX idx_outbox_unpublished ON outbox_events (created_at) WHERE published_at IS NULL;
