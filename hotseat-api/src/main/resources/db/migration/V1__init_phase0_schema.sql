-- Phase 0 Schema: Core tables for HotSeat
-- NOTE: ticket_tiers intentionally omits CHECK (available_quantity >= 0 AND available_quantity <= total_quantity)
-- in Phase 0 so the Oversell Hammer drill visibly exposes lost updates & inventory corruption.
-- That constraint is enforced in Phase 1.

CREATE TABLE events (
    id            UUID PRIMARY KEY,
    name          VARCHAR(255) NOT NULL,
    starts_at     TIMESTAMPTZ  NOT NULL,
    sale_opens_at TIMESTAMPTZ  NOT NULL,
    status        VARCHAR(32)  NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE ticket_tiers (
    id                 UUID PRIMARY KEY,
    event_id           UUID        NOT NULL REFERENCES events (id) ON DELETE CASCADE,
    name               VARCHAR(128) NOT NULL,
    price_cents        BIGINT      NOT NULL,
    total_quantity     INTEGER     NOT NULL,
    available_quantity INTEGER     NOT NULL,
    version            BIGINT      NOT NULL DEFAULT 0,
    allocation_mode    VARCHAR(32) NOT NULL DEFAULT 'QUANTITY_POOL'
);

CREATE INDEX idx_ticket_tiers_event_id ON ticket_tiers (event_id);

CREATE TABLE reservations (
    id              UUID PRIMARY KEY,
    user_id         VARCHAR(128) NOT NULL,
    tier_id         UUID         NOT NULL REFERENCES ticket_tiers (id),
    quantity        INTEGER      NOT NULL,
    status          VARCHAR(32)  NOT NULL,
    expires_at      TIMESTAMPTZ  NOT NULL,
    payment_id      VARCHAR(128),
    idempotency_key VARCHAR(128),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE INDEX idx_reservations_tier_status ON reservations (tier_id, status);
CREATE INDEX idx_reservations_expiring
    ON reservations (expires_at)
    WHERE status IN ('HELD', 'PAYMENT_PENDING');

CREATE TABLE idempotency_records (
    idempotency_key VARCHAR(128) PRIMARY KEY,
    request_hash    VARCHAR(128) NOT NULL,
    http_status     INTEGER      NOT NULL,
    response_body   TEXT         NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    expires_at      TIMESTAMPTZ  NOT NULL
);
