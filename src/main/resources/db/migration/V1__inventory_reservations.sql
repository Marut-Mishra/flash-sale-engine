-- Stock per SKU. `available` is the only number that matters under contention.
CREATE TABLE inventory (
    sku         VARCHAR(64)  PRIMARY KEY,
    name        VARCHAR(200) NOT NULL,
    total       INT          NOT NULL CHECK (total >= 0),
    available   INT          NOT NULL,
    version     BIGINT       NOT NULL DEFAULT 0,   -- optimistic-lock token; every writer bumps it
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    -- Last line of defence: even a buggy code path cannot oversell or over-restore.
    CONSTRAINT available_in_range CHECK (available >= 0 AND available <= total)
);

CREATE TABLE reservations (
    id               UUID         PRIMARY KEY,
    sku              VARCHAR(64)  NOT NULL REFERENCES inventory (sku),
    user_id          VARCHAR(64)  NOT NULL,
    quantity         INT          NOT NULL CHECK (quantity BETWEEN 1 AND 5),
    status           VARCHAR(16)  NOT NULL CHECK (status IN ('HELD', 'CONFIRMED', 'CANCELLED', 'EXPIRED')),
    idempotency_key  VARCHAR(120) UNIQUE,
    expires_at       TIMESTAMPTZ  NOT NULL,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    confirmed_at     TIMESTAMPTZ,
    ended_at         TIMESTAMPTZ
);

-- One live reservation per user per SKU: stops a bot (or a double-click) taking several units.
-- Partial, so a user can try again after their hold expires or is cancelled.
CREATE UNIQUE INDEX uq_live_reservation_per_user
    ON reservations (sku, user_id) WHERE status IN ('HELD', 'CONFIRMED');

-- The expiry sweeper only ever scans live holds, ordered by deadline.
CREATE INDEX idx_reservations_expiring ON reservations (expires_at) WHERE status = 'HELD';
