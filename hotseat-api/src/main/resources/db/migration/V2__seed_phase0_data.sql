-- Seed 50 events x 3 tiers (150 tiers total) so:
--   1. Event #1 (Flash-Sale Headliner) has a predictable UUID & 50 VIP Flash Tickets for the Oversell Hammer drill.
--   2. GET /api/v1/events returns 50 events, triggering 1 + 50 = 51 SQL queries under jpa-naive N+1 browsing.

INSERT INTO events (id, name, starts_at, sale_opens_at, status)
VALUES (
    '00000000-0000-0000-0000-000000000001',
    'HotSeat World Tour — Flash Sale Opening Night',
    now() + interval '30 days',
    now() - interval '1 hour',
    'ON_SALE'
);

INSERT INTO ticket_tiers (id, event_id, name, price_cents, total_quantity, available_quantity, version, allocation_mode)
VALUES
    ('10000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000001', 'Flash VIP Floor', 15000, 50, 50, 0, 'QUANTITY_POOL'),
    ('10000000-0000-0000-0000-000000000002', '00000000-0000-0000-0000-000000000001', 'Lower Bowl', 9500, 200, 200, 0, 'QUANTITY_POOL'),
    ('10000000-0000-0000-0000-000000000003', '00000000-0000-0000-0000-000000000001', 'Upper Deck', 4500, 500, 500, 0, 'QUANTITY_POOL');

-- Generate Events #2..#50 with deterministic UUIDs and 3 tiers each
INSERT INTO events (id, name, starts_at, sale_opens_at, status)
SELECT
    ('00000000-0000-0000-0000-' || lpad(i::text, 12, '0'))::uuid,
    'Live Arena Show #' || i,
    now() + (i || ' days')::interval,
    now() - interval '1 day',
    'ON_SALE'
FROM generate_series(2, 50) AS s(i);

INSERT INTO ticket_tiers (id, event_id, name, price_cents, total_quantity, available_quantity, version, allocation_mode)
SELECT
    ('10000000-0000-' || lpad(t.tier_idx::text, 4, '0') || '-0000-' || lpad(i::text, 12, '0'))::uuid,
    ('00000000-0000-0000-0000-' || lpad(i::text, 12, '0'))::uuid,
    t.tier_name,
    t.price_cents,
    t.qty,
    t.qty,
    0,
    'QUANTITY_POOL'
FROM generate_series(2, 50) AS s(i)
CROSS JOIN (
    VALUES
        (1, 'VIP Pit', 12000, 100),
        (2, 'Standard', 7500, 300),
        (3, 'Balcony', 3500, 600)
) AS t(tier_idx, tier_name, price_cents, qty);
