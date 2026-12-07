# HotSeat (`hot-seat`): Hands-On System Design Blueprint

A 6-phase, experiment-driven backend project designed to take you from a naive single-node monolith to a resilient, observable distributed system by **breaking the system under load, measuring where it fails, and earning every architectural component**.

---

## 1. Learning Philosophy & Core Design Decisions

| Dimension | Agreed Choice | Why It Maximizes Learning |
| :--- | :--- | :--- |
| **Learning Style** | Hands-on iterative build (break -> measure -> evolve) | Every pattern is motivated by a reproducible bottleneck or correctness bug |
| **Domain** | **Flash-Sale & Ticket Booking (`HotSeat`)** | Combines read spikes, extreme hot-key write contention, strict inventory correctness, and async external side effects |
| **Backend Stack** | **Java 25 + Spring Boot** | Zero language friction; unlocks real JVM concurrency experiments (Virtual Threads vs. Platform Threads + HikariCP) |
| **Data Access** | **Dual: Spring `JdbcClient` (primary) + Spring Data JPA** | Benchmark explicit SQL locks (`FOR UPDATE`, `SKIP LOCKED`, atomic `UPDATE`) head-to-head against Hibernate (`@Version`, N+1, flush timing) |
| **Inventory Model** | **Tiered quantity pools + 5-min holds** (Phases 0–4), **Assigned seat maps** (Phase 5) | Experience single-row hot-key contention early, then per-seat locking & seat-map caching later |
| **External Boundary** | **Flaky Mock Payment Gateway** (standalone service) | Reproduces real-world latency, timeouts, duplicate webhooks, and hold-expiry vs. payment-capture races |
| **Evolution Strategy** | **Git milestone tags (`phase-0`..`phase-5`) + runtime strategy toggles** | `git diff` shows architectural evolution while runtime switches enable live A/B k6 benchmarks |
| **Messaging** | **Apache Kafka (KRaft mode)** | Production-grade partitioned log, consumer groups, ordering keys, offsets, and Dead-Letter Topics |
| **Observability & Chaos** | **Prometheus + Grafana + Jaeger (OTel) + k6 + Toxiproxy** | 100% backend & real telemetry focus—no frontend distraction |

> [!IMPORTANT]
> **The Golden Rule of Every Phase:** Never add a distributed component (Redis, Kafka, read replicas, waiting room) until you have first **run a k6 load test or chaos drill that breaks the previous phase** and saved the failing metrics in `benchmarks/`.

---

## 2. Target End-State Architecture (Phase 5)

```mermaid
flowchart LR
    K6["k6 Load Generator"] -->|"HTTP / Traffic Spikes"| LB["Nginx Load Balancer"]
    LB --> APP1["HotSeat API #1"]
    LB --> APP2["HotSeat API #2"]
    LB --> APP3["HotSeat API #3"]

    APP1 & APP2 & APP3 --> REDIS["Redis (Cache, Rate Limit, Waiting Room, Lua Gate)"]
    APP1 & APP2 & APP3 -->|"Writes + Read-Your-Own-Writes"| PG_P["PostgreSQL Primary"]
    APP1 & APP2 & APP3 -->|"Browse Reads"| PG_R["PostgreSQL Read Replica"]

    APP1 -->|"Outbox Relay"| KAFKA["Apache Kafka (KRaft)"]
    KAFKA --> WORKER["Fulfillment & Notification Workers"]
    KAFKA --> DLT["Dead-Letter Topic"]

    APP1 & APP2 & APP3 -->|"via Toxiproxy"| PAY["Flaky Mock Payment Gateway"]
    PAY -->|"Async Webhooks (with duplicates)"| LB

    APP1 & APP2 & APP3 & WORKER & PAY -->|"OTLP Traces"| JAEGER["Jaeger"]
    APP1 & APP2 & APP3 & PG_P & REDIS & KAFKA -->|"Metrics Scrape"| PROM["Prometheus"]
    PROM --> GRAF["Grafana Dashboards"]
```

---

## 3. Repository Layout & Runtime Strategy Toggles

Create a dedicated standalone repository (`hot-seat`) with this structure:

```text
hot-seat/
├── docker/
│   ├── docker-compose.base.yml          # Postgres Primary, Prometheus, Grafana, Jaeger
│   ├── docker-compose.redis.yml         # Phase 2+: Redis
│   ├── docker-compose.kafka.yml         # Phase 4+: Apache Kafka (KRaft) + Kafka UI
│   ├── docker-compose.scale.yml         # Phase 5: Nginx LB, 3x App, Postgres Replica, Toxiproxy
│   └── observability/                   # prometheus.yml, grafana dashboards & provisioning
├── hotseat-api/                         # Main Spring Boot service (Java 25)
│   └── src/main/java/com/hotseat/
│       ├── catalog/                     # Event & tier browsing (JPA N+1 vs JDBC vs Redis cache)
│       ├── booking/                     # Pluggable BookingStrategy implementations
│       ├── payment/                     # Payment client, webhook handler, Saga compensation
│       ├── outbox/                      # Transactional outbox table + Kafka relay
│       ├── waitingroom/                 # Token bucket rate limiter + admission queue
│       └── seats/                       # Phase 5 assigned seat map module
├── mock-payment-gateway/                # Standalone Spring Boot flaky payment provider
├── hotseat-worker/                      # Phase 4+ Kafka consumer (ticket issuance, email, DLT)
├── load-tests/
│   ├── k6/                              # Scenario scripts per phase (flash-sale, browse, chaos)
│   └── chaos/                           # Toxiproxy & Docker kill shell scripts
└── benchmarks/
    ├── phase-0-baseline.md              # Recorded p50/p95/p99, RPS, errors, oversells, lessons
    ├── phase-1-concurrency.md
    └── ...
```

### Runtime Strategy Matrix (A/B Benchmarking)

Toggle strategies via Spring properties or profiles without rewriting code, so every experiment is repeatable:

| Config Property | Available Values | What You Compare Under Identical k6 Load |
| :--- | :--- | :--- |
| `hotseat.catalog.read-mode` | `jpa-naive`, `jpa-fetch-join`, `jdbc`, `redis-aside`, `redis-singleflight` | N+1 query explosion vs. JOIN vs. JDBC vs. cache stampede |
| `hotseat.booking.strategy` | `naive-read-modify-write`, `jpa-optimistic`, `jdbc-pessimistic`, `jdbc-atomic-update`, `redis-lua-gate` | Oversell race vs. retry storms vs. lock wait queues vs. in-memory atomic gate |
| `hotseat.booking.tx-boundary` | `hold-tx-during-payment`, `split-tx-with-hold` | HikariCP connection pool starvation when Payment Gateway stalls |
| `hotseat.threads.virtual` | `false`, `true` | Platform thread exhaustion vs. Virtual Threads hitting HikariCP ceiling |
| `hotseat.ratelimit.mode` | `none`, `token-bucket`, `waiting-room` | Shedding load cleanly vs. letting Postgres collapse |
| `hotseat.events.publish-mode` | `direct-kafka`, `transactional-outbox` | Lost events on post-commit crash vs. at-least-once delivery |
| `hotseat.db.read-routing` | `primary-only`, `replica-always`, `replica-with-ryow` | Stale reads right after checkout vs. Read-Your-Own-Writes consistency |

---

## 4. Core Domain Model, State Machine & SQL Schema

### Order / Reservation State Machine

```mermaid
stateDiagram-v2
    [*] --> HELD : Reserve inventory (TTL = 5 min)
    HELD --> PAYMENT_PENDING : User initiates checkout
    PAYMENT_PENDING --> CONFIRMED : Payment succeeds before expiry
    HELD --> EXPIRED : Hold TTL elapsed (Sweeper releases stock)
    PAYMENT_PENDING --> EXPIRED : Hold TTL elapsed before capture
    EXPIRED --> REFUND_REQUIRED : Late payment webhook arrives (Saga!)
    REFUND_REQUIRED --> REFUNDED : Compensating refund succeeds
    PAYMENT_PENDING --> FAILED : Payment declined (stock released)
```

### Core PostgreSQL Tables (Flyway `V1` -> `V5`)

1. **`events`** (`id`, `name`, `starts_at`, `sale_opens_at`, `status`, `created_at`)
2. **`ticket_tiers`** (`id`, `event_id`, `name`, `price_cents`, `total_quantity`, `available_quantity`, `version`, `allocation_mode`)
   - `CHECK (available_quantity >= 0 AND available_quantity <= total_quantity)` — database-level safety net you intentionally omit in `phase-0` (or observe failing) and enforce in `phase-1`!
3. **`reservations`** (`id`, `user_id`, `tier_id`, `quantity`, `status`, `expires_at`, `payment_id`, `idempotency_key`, `created_at`, `updated_at`)
   - `UNIQUE (user_id, idempotency_key)` for retry safety
   - Partial index for the sweeper: `CREATE INDEX idx_reservations_expiring ON reservations (expires_at) WHERE status IN ('HELD', 'PAYMENT_PENDING')`
4. **`idempotency_records`** (`idempotency_key`, `request_hash`, `http_status`, `response_body`, `created_at`, `expires_at`)
5. **`outbox_events`** (Phase 4: `id`, `aggregate_type`, `aggregate_id`, `event_type`, `payload_json`, `status`, `created_at`, `published_at`)
6. **`processed_events`** (Phase 4 worker deduplication: `event_id PK`, `consumer_group`, `processed_at`)
7. **`seats`** (Phase 5 assigned seat maps: `id`, `tier_id`, `section`, `row_label`, `seat_number`, `status`, `reservation_id`, `version`)

### Core HTTP API Contracts

- `GET /api/v1/events` & `GET /api/v1/events/{eventId}` — Browse catalog & live tier availability
- `POST /api/v1/reservations` (`Idempotency-Key` header) — Hold `N` tickets for 5 minutes
- `POST /api/v1/reservations/{id}/checkout` (`Idempotency-Key` header) — Trigger payment against Mock Payment Gateway
- `POST /api/v1/webhooks/payments` — Receive async payment status callbacks (supports out-of-order & duplicate deliveries)
- `POST /api/v1/waiting-room/{eventId}/join` & `GET /api/v1/waiting-room/{eventId}/status` — Phase 3 admission queue
- `GET /api/v1/events/{eventId}/seats` & `POST /api/v1/seats/hold` — Phase 5 assigned seat map

### Flaky Mock Payment Gateway (`mock-payment-gateway`)

Exposes payment endpoints (`POST /charges`, `POST /refunds`) plus a **Chaos Control API**:
- `POST /admin/chaos` with JSON:
  - `minLatencyMs` / `maxLatencyMs` / `p99SpikeMs`
  - `timeoutRate` (accepts charge silently, never responds—simulates unknown outcome!)
  - `error5xxRate`
  - `webhookDelayMs` & `duplicateWebhookRate` (sends the same webhook 2–3 times!)
  - `failAfterChargeBeforeResponse` (forces client retry -> proves why payment-provider idempotency keys matter)

---

## 5. The 6-Phase Evolution Roadmap

### Phase 0: Naive Monolith & Breaking It (`tag: phase-0`)

**Build:**
- Single `hotseat-api` + PostgreSQL + `mock-payment-gateway` + Prometheus/Grafana/Jaeger.
- Implement `jpa-naive` catalog browsing (lazy-loaded `@OneToMany` tiers causing N+1 queries) and `naive-read-modify-write` booking (`SELECT available` -> Java `if` check -> `UPDATE`).
- Intentionally call `mock-payment-gateway` *inside* `@Transactional` (`hold-tx-during-payment`).

**Break It (k6 Drills):**
1. **Oversell Hammer:** 200 concurrent virtual users fighting for 50 tickets -> watch `available_quantity` go wrong and **70+ tickets sold for 50 seats** (lost update anomaly).
2. **N+1 Explosion:** Browse 50 events at 100 RPS -> watch Postgres query count explode 51x in Jaeger spans & `pg_stat_statements`.
3. **Slow-Payment Pool Collapse:** Set Mock Payment Gateway latency to `3000ms` -> watch HikariCP's 10 connections saturate in 1 second, causing even unrelated `GET /events` requests to time out with `HikariPool connection is not available`.

**Exit Criteria:** Save exact failure numbers (oversell count, p99 latency, HikariCP pending threads, query count/req) in `benchmarks/phase-0-baseline.md`.

---

### Phase 1: Correctness, DB Concurrency & Idempotency (`tag: phase-1`)

**Build:**
- **4 Pluggable Booking Strategies** behind one interface:
  1. `jpa-optimistic` (`@Version` + retry loop with jittered backoff)
  2. `jdbc-pessimistic` (`SELECT ... FOR UPDATE` inside `JdbcClient`)
  3. `jdbc-atomic-update` (`UPDATE ticket_tiers SET available_quantity = available_quantity - :qty WHERE id = :id AND available_quantity >= :qty`)
  4. `jpa-fetch-join` vs `jdbc` for catalog reads
- **Split Transaction Boundary (`split-tx-with-hold`):** Commit `HELD` reservation first (releasing the DB connection in <5ms), call Mock Payment Gateway *outside* any DB transaction, then finalize `CONFIRMED` in a short second transaction.
- **Idempotency Keys:** Client-supplied `Idempotency-Key` stored in `idempotency_records` + forwarded to Mock Payment Gateway so double-clicks and retry storms never double-charge or double-book.
- **Hold-Expiry Sweeper:** Scheduled worker using `SELECT id FROM reservations WHERE status IN ('HELD','PAYMENT_PENDING') AND expires_at < now() FOR UPDATE SKIP LOCKED LIMIT 100` to release abandoned holds safely.
- **Java 25 Concurrency Experiment:** Toggle `spring.threads.virtual.enabled=true/false` under slow payments and inspect HikariCP & JVM metrics in Grafana.

**Experiments & Insights:**
- Compare throughput & p99 across `jpa-optimistic` (high contention = retry storm!) vs `jdbc-pessimistic` (row lock queue) vs `jdbc-atomic-update` (minimal lock hold time).
- Verify **0 oversells** across 500 concurrent VUs fighting for 100 tickets.
- Verify **0 double charges** when Payment Gateway enables `timeoutRate = 0.25` and k6 retries timed-out checkouts with the same `Idempotency-Key`.

---

### Phase 2: Read Scaling & Caching Under Thundering Herds (`tag: phase-2`)

**Break Phase 1 First:**
- Simulate a Taylor Swift-style pre-sale: **95% reads (`GET /events/{id}`), 5% writes**, ramping to 1,500+ RPS. Watch PostgreSQL CPU hit 100% purely from reading hot event metadata & availability.

**Build:**
- Add **Redis** (`docker-compose.redis.yml`).
- Implement pluggable catalog caching:
  - `redis-aside` (basic cache-aside with short TTL, e.g., 5–15s, + event-driven invalidation on tier changes)
  - **Cache Penetration guard:** Cache negative lookups (`NULL` sentinel for non-existent `eventId`s) so bogus IDs can't bypass Redis to hammer Postgres.
  - **Cache Stampede / Thundering Herd guard (`redis-singleflight`):** When a hot key expires under 1,000 concurrent readers, compare naive `redis-aside` (all 1,000 slam Postgres simultaneously) against singleflight / Redis distributed mutex + stale-while-revalidate.
  - Optional **L1 Caffeine + L2 Redis** (2-level cache) and observe cross-node staleness tradeoffs.

**Experiments & Insights:**
- Trigger a simultaneous TTL expiry on the hottest event under 500 concurrent readers: compare Postgres QPS spike in `redis-aside` vs `redis-singleflight` in Grafana.

---

### Phase 3: High-Contention Write Absorption & Traffic Shaping (`tag: phase-3`)

**Break Phase 2 First:**
- Simulate the exact second a flash sale opens (`10:00:00.000`): **1,000+ VUs simultaneously POST `/reservations` for the exact same `ticket_tier` row**. Even with `jdbc-atomic-update`, all 1,000 transactions serialize on one PostgreSQL row lock, queuing connections and driving p99 into seconds.

**Build:**
- **Distributed Rate Limiting (Redis Lua):** Per-user and per-IP Token Bucket / Sliding Window rate limiter returning `429 Too Many Requests` + `Retry-After`.
- **Redis Atomic Lua Inventory Gate (`redis-lua-gate`):**
  - Pre-load tier inventory into Redis before sale open.
  - Run an atomic Lua script that checks per-user purchase cap, decrements stock in microseconds, and records a hold token—rejecting sold-out requests in `<2ms` without ever touching PostgreSQL!
  - Only winning reservations proceed to PostgreSQL persistence; expired holds atomically restore stock to both Postgres and Redis (reconciliation job audits drift).
- **Virtual Waiting Room (Admission Queue):**
  - When active booking concurrency exceeds a threshold, newcomers enter a Redis Sorted Set (`ZADD waiting_room:{eventId} <timestamp> <userId>`).
  - A token dispenser admits `N` users/second with signed short-lived admission JWTs/tokens, smoothing a 10,000-user spike into steady 200 RPS checkout flow.

**Experiments & Insights:**
- Compare Postgres CPU, HikariCP active connections, and p99 latency between `jdbc-atomic-update` and `redis-lua-gate` + `waiting-room` during a 1,000-VU flash-sale spike.

---

### Phase 4: Async Decoupling, Outbox, Apache Kafka (KRaft) & Sagas (`tag: phase-4`)

**Break Phase 3 First:**
- Add downstream post-confirmation steps (generate ticket PDF/QR payload, send confirmation email, update analytics).
- Enable `direct-kafka` mode + inject a crash point *between* PostgreSQL `COMMIT` and `kafkaTemplate.send(...)`: watch orders get marked `CONFIRMED` in Postgres while **tickets are never issued** (dual-write problem).
- Also enable `webhookDelayMs = 6000` with a short hold TTL (`5s`): watch the hold expire, stock get released to User B, and then User A's late payment webhook arrive—creating a **paid-but-expired ghost order**!

**Build:**
- Add **Apache Kafka (KRaft mode)** + `hotseat-worker` service (`docker-compose.kafka.yml`).
- **Topics & Partitioning:**
  - `booking.events` (key = `event_id` or `reservation_id` for per-order ordering; e.g., 6 partitions)
  - `booking.events.retry` & `booking.events.dlt` (Dead-Letter Topic for poison pills)
- **Transactional Outbox (`transactional-outbox`):**
  - Write `reservations` update + `outbox_events` row in the **same PostgreSQL transaction**.
  - Dedicated Outbox Relay polls `outbox_events` (`FOR UPDATE SKIP LOCKED`), publishes to Kafka with `acks=all` & `enable.idempotence=true`, and marks rows published.
- **Idempotent Consumers (`hotseat-worker`):**
  - Deduplicate via `processed_events` table (`INSERT ... ON CONFLICT DO NOTHING`) so Kafka at-least-once redeliveries and duplicate payment webhooks never emit two tickets or two emails.
- **Saga Compensating Refund:**
  - If a `payment.succeeded` webhook arrives for a reservation already transitioned to `EXPIRED`, transition to `REFUND_REQUIRED`, emit a `refund.requested` outbox event, and have a worker call `POST /refunds` on the Payment Gateway until `REFUNDED`.

**Experiments & Insights:**
- Kill `hotseat-api` right after DB commit -> verify Outbox Relay delivers the event once restarted (0 lost confirmations).
- Pause Kafka broker for 20s -> verify checkouts still commit cleanly and backlog drains smoothly once Kafka returns (watch consumer lag in Grafana).
- Trigger 50% duplicate webhooks + late payment race -> verify 0 duplicate tickets and 100% automatic compensating refunds.

---

### Phase 5: Horizontal Scale, Assigned Seats, Read Replicas & Chaos Drills (`tag: phase-5`)

**Build:**
- **Horizontal Scaling:** Run **3 instances of `hotseat-api`** behind **Nginx** load balancer (`docker-compose.scale.yml`), proving statelessness (no in-memory locks/rate-limiters; Redis & Postgres coordinate everything).
- **PostgreSQL Primary + Streaming Read Replica:**
  - Route `GET /events` traffic to the Read Replica (`replica-always`) and artificially add replication delay via Toxiproxy.
  - Reproduce the **stale read bug** (user confirms booking, immediately refreshes `GET /reservations/{id}` and sees `HELD` or `404`).
  - Fix it with **Read-Your-Own-Writes routing (`replica-with-ryow`)** using a short-lived session/cookie LSN or primary-pinning token after writes.
- **Assigned Seat Maps (`seats` module):**
  - Add a venue with 2,000 numbered seats (`Section / Row / Seat`).
  - Handle concurrent holds with `SELECT ... FROM seats WHERE id IN (...) ORDER BY id FOR UPDATE` (consistent lock ordering to **prevent deadlocks** when User A picks Seats `[1, 2]` and User B picks Seats `[2, 1]`!).
  - Cache seat-map availability bitmap/JSON in Redis with fast invalidation.
- **Resilience4j Patterns:**
  - Circuit Breaker + Timeout + Bulkhead around `mock-payment-gateway` so a dead payment provider fails fast instead of cascading into browse/waiting-room traffic.

**Chaos Playbook (Toxiproxy + Docker Kill Drills):**
1. **Redis Outage Drill:** Stop Redis mid-sale -> verify graceful degradation or controlled fail-closed behavior (never silent overselling!).
2. **Payment Gateway Blackhole:** Inject 10s latency via Toxiproxy -> verify Circuit Breaker trips `OPEN`, browse endpoints stay `<50ms` p99, and no HikariCP exhaustion occurs.
3. **App Instance Kill:** `docker kill hotseat-api-2` under active k6 traffic -> verify Nginx routes around dead node, in-flight retries succeed via idempotency keys, and 0 outbox events are lost.
4. **Deadlock Torture Test:** 100 VUs reserving overlapping pairs of assigned seats in randomized order -> compare unsorted locking (Postgres deadlocks!) vs. sorted `ORDER BY id` locking (0 deadlocks).

---

## 6. Automated Correctness Invariants (Run After Every Load Test)

Never trust HTTP `200 OK` alone. Every k6 run should finish with an automated **Invariant Audit Script** that queries Postgres, Redis, and the Mock Payment Gateway and fails loudly if any invariant breaks:

1. **Zero Oversell Invariant:** For every tier, `SUM(confirmed + active_held quantities) + available_quantity == total_quantity`, and `available_quantity >= 0`.
2. **Payment-to-Order Conservation:** Every successful charge at `mock-payment-gateway` maps to either exactly one `CONFIRMED` reservation OR one `REFUNDED` reservation (zero orphaned charges).
3. **Zero Stuck Holds:** After `hold_ttl + sweeper_grace`, zero reservations remain in `HELD` or `PAYMENT_PENDING` past `expires_at`.
4. **Outbox Completeness:** Every `CONFIRMED` reservation has a corresponding `PUBLISHED` outbox event and exactly one `processed_events` row in `hotseat-worker`.
5. **Redis-Postgres Reconciliation:** Once load drains, Redis remaining stock equals PostgreSQL `available_quantity` (or reconciliation delta is logged and repaired).

---

## 7. Benchmark Log Template (`benchmarks/phase-N.md`)

Keep a short lab notebook entry for every phase so you build true engineering intuition (and killer interview stories):

```markdown
## Phase X — [Experiment Name]
- **Config / Strategy:** `booking.strategy=...`, `threads.virtual=...`, `instances=1`
- **Workload:** k6 script, VUs, duration, read/write ratio, chaos injected
- **Results:** Throughput (RPS), p50 / p95 / p99 latency, Error %, Oversells, Orphaned Charges
- **Bottleneck Evidence:** Top Grafana metric / Jaeger span / `EXPLAIN ANALYZE` finding
- **Architectural Change & Tradeoff:** What we changed, what improved, and what new complexity/failure mode it introduced
```

---

## 8. Suggested Execution Cadence

1. **Create the `hot-seat` repo** outside `currency-analyzer-java` and initialize Git.
2. **Start with Phase 0** (takes ~1–2 sessions): get Docker Compose (Postgres + Prometheus + Grafana + Jaeger), `hotseat-api`, `mock-payment-gateway`, the Invariant Audit Script, and your first k6 oversell + slow-payment scripts running.
3. **Tag `phase-0`** once you've successfully *broken* it and logged the baseline numbers.
4. **Iterate through Phases 1–5**, tagging each milestone and keeping strategy toggles runnable so you can always re-run head-to-head A/B benchmarks.
