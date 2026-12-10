# HotSeat (`hot-seat`)

An experiment-driven, 6-phase hands-on system design lab built in **Java 25 + Spring Boot** following the [System Design Blueprint](system_design_blueprint.md).

> **Golden Rule:** Never add a distributed component (Redis, Kafka, read replicas, waiting room) until you first break the previous phase under load, measure where it fails, and log the baseline in `benchmarks/`.

---

## Phase 0 Quickstart (Naive Monolith & Failure Drills)

### 1. Start Infrastructure (Postgres + Prometheus + Grafana + Jaeger)

```powershell
docker compose -f docker/docker-compose.base.yml up -d
```

Observability UIs:
- **Grafana:** http://localhost:3000 (`admin` / `admin` — open **HotSeat — Observability & Bottlenecks** dashboard)
- **Jaeger (Traces + SQL Spans):** http://localhost:16686
- **Prometheus:** http://localhost:9090

### 2. Build & Run Both Services (Java 25)

Set `JAVA_HOME` to JDK 25 if needed:

```powershell
$env:JAVA_HOME = "D:\Program Files\Java\jdk-25.0.4.1"
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
mvn clean package -DskipTests
```

Start `mock-payment-gateway` (port `8081`) in Terminal 1:

```powershell
mvn -pl mock-payment-gateway spring-boot:run
```

Start `hotseat-api` (port `8080`) in Terminal 2:

```powershell
mvn -pl hotseat-api spring-boot:run
```

### 3. Trigger the 3 Phase 0 Failure Drills (Lab Console UI or CLI)

**Option A — Built-in Lab Console UI (Recommended):**
Open **http://localhost:8080/lab.html** (or `http://localhost:8080/`) to launch any Dockerized k6 drill with one click, stream live k6 output, view the automated Invariant Audit (`PASS`/`FAIL`), and toggle `mock-payment-gateway` chaos settings.

**Option B — PowerShell CLI (k6 via Docker):**

**Drill 1 — Oversell Hammer** (200 VUs fighting for 50 tickets):

```powershell
.\load-tests\run-k6.ps1 -Script phase0-oversell-hammer.js
.\load-tests\audit-invariants.ps1
```

**Drill 2 — N+1 Query Explosion** (100 RPS browsing 50 events):

```powershell
# Optional: reset pg_stat_statements before measuring
docker exec hotseat-postgres psql -U hotseat -d hotseat -c "SELECT pg_stat_statements_reset();"

.\load-tests\run-k6.ps1 -Script phase0-n-plus-1-browse.js
.\load-tests\audit-invariants.ps1
```

Inspect a `GET /api/v1/events` trace in Jaeger (`http://localhost:16686`) to see **51 SQL spans** per HTTP request.

**Drill 3 — Slow-Payment HikariCP Pool Collapse** (3000ms payment latency starves unrelated reads):

```powershell
.\load-tests\run-k6.ps1 -Script phase0-slow-payment-pool-collapse.js
```

Watch `hikaricp_connections_active`, `hikaricp_connections_pending`, and `503` errors spike in Grafana (`http://localhost:3000`).

### 4. Phase 1: Live Strategy Matrix & A/B Benchmarking

In Phase 1, you can toggle strategies live in the **Lab Console (`http://localhost:8080/lab.html`)** or via `POST /api/v1/admin/config`:
- **Catalog reads:** `jpa-naive` vs `jpa-fetch-join` vs `jdbc`
- **Booking concurrency:** `naive-read-modify-write` vs `jpa-optimistic` vs `jdbc-pessimistic` vs `jdbc-atomic-update`
- **Transaction boundary:** `hold-tx-during-payment` vs `split-tx-with-hold`
- **Java 25 Virtual Threads (startup env var):** `HOTSEAT_THREADS_VIRTUAL=true` or `false`

Phase 1 drills (`load-tests/k6/`):
- `phase1-concurrency-500vu.js` — 500 concurrent VUs fighting for 100 seats (0 oversells)
- `phase1-idempotent-timeout-retries.js` — 25% payment gateway timeout rate with client retries (0 double charges)

Recorded baselines & A/B comparisons:
- [benchmarks/phase-0-baseline.md](benchmarks/phase-0-baseline.md)
- [benchmarks/phase-1-concurrency.md](benchmarks/phase-1-concurrency.md)
- [benchmarks/phase-2-caching.md](benchmarks/phase-2-caching.md)
- [benchmarks/history.jsonl](benchmarks/history.jsonl) (auto-recorded by the Lab Console)

### 5. Phase 2: Redis Read Scaling, Stampede & Penetration Guards

Start Redis + `redis_exporter` alongside the base stack:

```powershell
docker compose -f docker/docker-compose.redis.yml up -d --wait
```

Phase 2 toggles (in `Lab Console` or `POST /api/v1/admin/config`):
- **Catalog reads:** `jdbc` vs `redis-aside` vs `redis-singleflight` (Stale-While-Revalidate + in-JVM singleflight + Redis mutex)
- **Cache Penetration guard:** `negativeCacheEnabled=true/false` (`cacheTtlSeconds`, `negativeTtlSeconds`)
- **Cache admin endpoints:** `GET /api/v1/admin/cache/stats` & `POST /api/v1/admin/cache/flush`

Phase 2 drills (`load-tests/k6/`):
- `phase2-presale-read-storm.js` — 1,500 RPS (95% read / 5% write) comparing `jdbc` vs `redis-aside` vs `redis-singleflight`
- `phase2-cache-stampede.js` — 200 concurrent readers + 4 forced cache flushes (`126 -> 5` DB queries)
- `phase2-cache-penetration.js` — 400 RPS of random missing event IDs (`5,743 -> 20` DB queries)
