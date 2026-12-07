# Phase 0 — Naive Monolith Baseline & Failure Drills

Recorded on `2026-12-07` against `hotseat-api` (Java 25.0.4.1, Spring Boot 3.5.16, HikariCP `max-pool-size=10`, `connection-timeout=3000ms`), `mock-payment-gateway`, and PostgreSQL 16.

---

## Drill 1 — Oversell Hammer (`phase0-oversell-hammer.js`)
- **Config / Strategy:** `hotseat.booking.strategy=naive-read-modify-write`, `hotseat.booking.tx-boundary=hold-tx-during-payment`, `hotseat.threads.virtual=false`, `instances=1`
- **Workload:** 200 concurrent VUs fighting for **50** Flash VIP Floor tickets (`10000000-0000-0000-0000-000000000001`), 1 ticket per VU (`per-vu-iterations`, 1 iteration/VU)
- **Results:**
  - Reservations created (`201 Created`): **198** (`197 CONFIRMED` + `1 HELD`)
  - Sold-out rejections (`409 Conflict`): **0**
  - **Oversells:** **148** (`198` booked vs `50` total capacity)
  - Final `available_quantity`: **19** (corrupted — DB still reports 19 seats left despite selling 198/50!)
  - Unexpected errors (`503` HikariCP timeout): **3** (`0.75%` of 400 HTTP requests)
  - Throughput (RPS): **75.02 req/s** (`37.51 iter/s`)
  - HTTP Latency (`http_req_duration`): **avg = 1.93s**, **p50 = 2.23s**, **p90 = 2.49s**, **p95 = 2.52s**, **max = 3.72s**
  - Orphaned Charges: **0** (`197` gateway `SUCCEEDED` charges == `197` DB `CONFIRMED` reservations)
- **Bottleneck / Failure Evidence:**
  - `load-tests/audit-invariants.ps1` exited `1` (`AUDIT RESULT: FAILED`):
    ```text
    tier=10000000-0000-0000-0000-000000000001 (Flash VIP Floor) total=50 available=19 confirmed=197 held=1 booked=198 oversold=148
    ```
  - Textbook **Lost Update Anomaly** under PostgreSQL `READ COMMITTED`: concurrent transactions read stale `available_quantity`, inserted `reservations`, and overwrote `available_quantity = stale - 1`. Notably, `available_quantity` never even went negative (`19 >= 0`), proving a `CHECK (available_quantity >= 0)` constraint alone cannot prevent lost updates without proper row locking / atomic decrement / optimistic versioning.
- **Architectural Change & Tradeoff (for Phase 1):**
  - Introduce pluggable DB concurrency strategies (`jpa-optimistic` with `@Version` + jittered retries, `jdbc-pessimistic` with `SELECT ... FOR UPDATE`, `jdbc-atomic-update` with `UPDATE ... SET available_quantity = available_quantity - :qty WHERE id = :id AND available_quantity >= :qty`) plus a DB-level `CHECK (available_quantity >= 0 AND available_quantity <= total_quantity)` safety net.

---

## Drill 2 — N+1 Explosion (`phase0-n-plus-1-browse.js`)
- **Config / Strategy:** `hotseat.catalog.read-mode=jpa-naive`, `instances=1`, HikariCP `max-pool-size=10`
- **Workload:** Target **100 RPS** (`constant-arrival-rate`) for 20s calling `GET /api/v1/events` across **50 seeded events × 3 tiers** (max 150 VUs)
- **Results:**
  - Achieved Throughput: **44.30 RPS** (`996` completed requests; **1,005 dropped iterations** because all 150 VUs saturated)
  - Success vs Failure: **845** `200 OK` (`84.83%`) / **151** `503` HikariCP timeouts (`15.16%`)
  - HTTP Latency (`http_req_duration`): **avg = 2.94s**, **p50 = 3.08s**, **p90 = 3.31s**, **p95 = 3.36s**, **max = 3.84s**
  - SQL queries per `200 OK` HTTP request: **51** (`1` query on `events` + `50` lazy queries on `ticket_tiers`)
  - `pg_stat_statements` totals across 845 successful requests:
    - `SELECT ... FROM events`: **845 calls** (`359.2ms` total, `0.425ms` mean)
    - `SELECT ... FROM ticket_tiers WHERE event_id = ?`: **42,250 calls** (`5,336.1ms` total, `0.126ms` mean) — exact `50.0x` N+1 multiplier!
- **Bottleneck / Failure Evidence:**
  - Jaeger sample trace (`traceID=64123049f6043bb550a008392277480c` for `GET /api/v1/events`): **104 spans** (HTTP root + connection + 51 JDBC query/result-set pairs) for a single catalog browse request.
  - Because each request held a HikariCP connection across 51 sequential network round-trips to Postgres, 10 connections maxed out around ~44 RPS, causing 151 connection acquire timeouts.
- **Architectural Change & Tradeoff (for Phase 1):**
  - Add `jpa-fetch-join` (`LEFT JOIN FETCH`) and `jdbc` single-query catalog read strategies to reduce 51 round-trips/request down to 1.

---

## Drill 3 — Slow-Payment Pool Collapse (`phase0-slow-payment-pool-collapse.js`)
- **Config / Strategy:** `hotseat.booking.tx-boundary=hold-tx-during-payment`, HikariCP `max-pool-size=10`, `connection-timeout=3000ms`, `mock-payment-gateway` chaos `minLatencyMs=3000, maxLatencyMs=3200`
- **Workload:** 20 concurrent checkout VUs (`POST /reservations` + `POST /reservations/{id}/checkout`) + 10 unrelated read-only catalog browse VUs (`GET /api/v1/events/{id}`) for 25s
- **Results:**
  - **Unrelated Catalog Browse (`GET /api/v1/events/{id}`):**
    - `200 OK`: **50** (`55.6%`)
    - `5xx` (`503` HikariCP pool exhaustion): **40** (**44.4% error rate on an endpoint that never calls the payment gateway!**)
  - **Slow Checkouts:**
    - `200 OK`: **85** (`68.5%`) / Errors: **39** (`31.5%`)
  - Overall HTTP failure rate: **24.38%** (`79 / 324` requests)
  - Overall HTTP Latency (`http_req_duration`): **avg = 2.27s**, **p50 = 3.00s**, **p90 = 3.21s**, **p95 = 3.27s**, **max = 6.17s**
- **Bottleneck / Failure Evidence (Prometheus):**
  - `max_over_time(hikaricp_connections_active{application="hotseat-api"}[10m])`: **10 / 10** (100% pool saturation)
  - `max_over_time(hikaricp_connections_pending{application="hotseat-api"}[10m])`: **187** waiting threads (peak across Phase 0 drills)
  - `hikaricp_connections_timeout_total{application="hotseat-api"}`: **233** total acquire timeouts (`3` in Drill 1 + `151` in Drill 2 + `79` in Drill 3)
  - Holding `@Transactional` across the 3-second synchronous HTTP call to `mock-payment-gateway` pinned all 10 HikariCP connections idle while waiting on external network I/O, starving completely unrelated read traffic.
- **Architectural Change & Tradeoff (for Phase 1):**
  - Implement `split-tx-with-hold`: commit `HELD` in `<5ms`, release the DB connection, call `mock-payment-gateway` *outside* any DB transaction (with forwarded `Idempotency-Key`), and confirm `CONFIRMED` in a short second transaction. Pair with a `FOR UPDATE SKIP LOCKED` hold-expiry sweeper for abandoned/timed-out holds.
