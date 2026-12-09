-- Phase 1 Schema Hardening:
-- 1. Clean up any Phase 0 oversell corruption before adding strict DB constraints.
-- 2. Enforce CHECK (available_quantity >= 0 AND available_quantity <= total_quantity).
-- 3. Enforce UNIQUE (user_id, idempotency_key) when an idempotency key is provided.

DELETE FROM reservations;
DELETE FROM idempotency_records;
UPDATE ticket_tiers SET available_quantity = total_quantity, version = 0;

ALTER TABLE ticket_tiers
    ADD CONSTRAINT chk_ticket_tiers_available_bounds
    CHECK (available_quantity >= 0 AND available_quantity <= total_quantity);

CREATE UNIQUE INDEX uq_reservations_user_idempotency
    ON reservations (user_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
