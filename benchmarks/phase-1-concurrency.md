# Phase 1 — Correctness, DB Concurrency, Split-TX, Idempotency & Java 25 Virtual Threads

Recorded on `2026-12-08` against `hotseat-api` (Java 25.0.4.1, Spring Boot 3.5.16, HikariCP `max-pool-size=10`, `connection-timeout=3000ms`), `mock-payment-gateway`, and PostgreSQL 16 (with Flyway `V3` `CHECK (available_quantity >= 0 AND available_quantity <= total_quantity)` + `UNIQUE (user_id, idempotency_key)`).

All runs were also automatically recorded into [benchmarks/history.jsonl](history.jsonl) for live side-by-side A/B comparison inside `http://localhost:8080/lab.html`.

---

## Experiment 1 — Fixing N+1 Catalog Reads (`phase0-n-plus-1-browse.js`, 100 RPS target, 50 events)

| Strategy | Achieved RPS | p50 | p95 | p99 | Error % | Jaeger Spans / Req |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| **Phase 0: `jpa-naive`** | `44.30` *(1,005 dropped)* | `3,080ms` | `3,360ms` | `n/a` | **`15.16%`** | **104 spans** *(51 SQL)* |
| **Phase 1: `jpa-fetch-join`** | **`99.98`** | `8.88ms` | `16.52ms` | `103.57ms` | **`0.00%`** | ~4 spans *(1 SQL)* |
| **Phase 1: `jdbc` (single query)** | **`100.05`** | **`6.64ms`** | **`9.65ms`** | **`11.70ms`** | **`0.00%`** | **4 spans** *(1 SQL)* |

- **Evidence:** Jaeger trace `d4c75db10567f9ab3bfbe05e159d9ac9` for `GET /api/v1/events` (`jdbc`) dropped from **104 spans → 4 spans** (`1 HTTP + 1 connection + 1 query + 1 result-set`).
- **Key Insight:** Eliminating N+1 (`51 → 1` query) cut p50 latency by **~460x** (`3,080ms → 6.64ms`). Going further from Hibernate `jpa-fetch-join` to `JdbcClient` (`jdbc`) cut **p99 latency nearly 9x** (`103.57ms → 11.70ms`) by avoiding Hibernate entity hydration, proxy creation, and persistence-context overhead.

---

## Experiment 2 — Fixing HikariCP Pool Collapse (`phase0-slow-payment-pool-collapse.js`, 3,000ms payment latency)

Workload: 20 looping checkout VUs + 10 unrelated read-only catalog browse VUs (`GET /api/v1/events/{id}`) for 25s.

| Config | Unrelated Browse `200 OK` | Unrelated Browse `5xx` | Checkouts `200 OK` | Overall `p50` | Overall Error % | Invariant Audit |
| :--- | ---: | ---: | ---: | ---: | ---: | :---: |
| **Phase 0: `hold-tx-during-payment`** | `50` | **`40` (`44.4%` fail!)** | `85` *(39 err)* | `3,000ms` | **`24.38%`** | — |
| **Phase 1: `split-tx-with-hold` (Platform Threads)** | **`2,133`** | **`0` (`0.00%`)** | **`164`** *(0 err)* | **`6.33ms`** | **`0.00%`** | **PASS** |
| **Phase 1: `split-tx-with-hold` (Java 25 Virtual Threads)** | **`2,074`** | **`0` (`0.00%`)** | **`160`** *(0 err)* | **`9.69ms`** | **`0.00%`** | **PASS** |

- **Key Insight:** Splitting the transaction boundary (`TX1 <3ms` → release HikariCP connection → external 3s HTTP charge → `TX2 <3ms`) drove unrelated browse errors from **44.4% → 0.00%**, increased successful browse volume **42x** (`50 → 2,133`), and doubled checkout throughput (`85 → 164`) with **`hikaricp_connections_timeout_total = 0`**.

---

## Experiment 3 — 500-VU Concurrency Shootout (`phase1-concurrency-500vu.js`, 500 VUs → 100 Tickets)

| Booking Strategy | Confirmed | Oversells | p50 | p95 | p99 | Optimistic Retries | Invariant Audit |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | :---: |
| **Phase 0: `naive-read-modify-write`** *(200 VUs → 50 seats)* | `197` | **`148`** | `2,230ms` | `2,520ms` | `n/a` | `0` | **FAIL** |
| **Phase 1: `jpa-optimistic` (`@Version` + retry)** | **`100`** | **`0`** | `1,340ms` | `1,520ms` | `1,586ms` | **`722`** *(0 exhausted)* | **PASS** |
| **Phase 1: `jdbc-pessimistic` (`SELECT FOR UPDATE`)** | **`100`** | **`0`** | `794ms` | `1,060ms` | `1,126ms` | `0` | **PASS** |
| **Phase 1: `jdbc-atomic-update` (Platform Threads)** | **`100`** | **`0`** | `590ms` | `823ms` | `897ms` | `0` | **PASS** |
| **Phase 1: `jdbc-atomic-update` (Java 25 Virtual Threads)** | **`100`** | **`0`** | **`378ms`** | **`857ms`** | **`937ms`** | `0` | **PASS** |

*(Note: k6 reports `http_req_failed = 66.45%` on 500-VU runs because 400 out of 500 buyers legitimately receive `409 Conflict` Sold Out!)*

- **Tradeoffs Observed:**
  1. **`jpa-optimistic`:** 0 oversells, but **722 wasted retries** (`hotseat_booking_optimistic_retries_total = 722`) created a retry storm — making it the slowest under hot-key contention (`p95 = 1.52s`). Great for *low-contention* updates, poor for flash-sale hot rows.
  2. **`jdbc-pessimistic` (`FOR UPDATE`):** Eliminated retry storms (`p95 = 1.06s`, 30% faster than optimistic), queuing transactions cleanly on the row lock across 2 DB round-trips (`SELECT FOR UPDATE` → `UPDATE`).
  3. **`jdbc-atomic-update`:** Fastest (`p50 = 378–590ms`, `p95 = 823–857ms`) because PostgreSQL reads, validates `available_quantity >= :qty`, and decrements in **1 single round-trip** with minimal row-lock hold time.
  4. **Java 25 Virtual Threads (`spring.threads.virtual.enabled=true`):** Handled 500 concurrent HTTP connections with only **73 live OS threads** (peak 106) and `0` HikariCP timeouts — **however**, Virtual Threads remove the Tomcat platform-thread ceiling without increasing PostgreSQL's single-row lock throughput, meaning under 1,000+ VUs they will slam straight into HikariCP unless paired with Phase 3 rate limiting / waiting room!

---

## Experiment 4 — Idempotent Timeout Retries (`phase1-idempotent-timeout-retries.js`)

- **Chaos Injected:** `mock-payment-gateway` `timeoutRate = 0.25`, `timeoutSleepMs = 600` (charges succeed silently on the gateway, then time out before replying!).
- **Workload:** 40 VUs each send a duplicate `POST /reservations` with the same `Idempotency-Key`, then checkout and retry any `502`/`504` up to 6 times using the same checkout `Idempotency-Key`.
- **Results:**
  - Duplicate reservation replays matched exact `reservationId`: **`40 / 40`**
  - Timed-out checkout retries executed: **`11`**
  - Final confirmed reservations: **`40 / 40`**
  - Double charges / Orphaned charges / Oversells: **`0` / `0` / `0`**
  - Invariant Audit: **`PASS`** (`Gateway succeeded = 40 == DB confirmed = 40`)

---

## Experiment 5 — Hold-Expiry Sweeper (`FOR UPDATE SKIP LOCKED`)

- **Test:** Set `holdTtlSeconds = 2`, created 5 `HELD` reservations without checking out (`available = 45, held = 5`), waited 3s, triggered sweep.
- **Result:** Sweeper transitioned all **`5`** expired holds to `EXPIRED` and restored `available_quantity` back to **`50`** (`held = 0, stuck = 0, auditPassed = True`).
