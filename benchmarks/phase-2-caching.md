# Phase 2 — Read Scaling & Caching Under Thundering Herds

Recorded on `2026-12-09` against `hotseat-api` (Java 25.0.4.1, Spring Boot 3.5.16), **Redis 7** (`docker/docker-compose.redis.yml`), and PostgreSQL 16.

All runs are recorded in [benchmarks/history.jsonl](history.jsonl) for side-by-side A/B comparison in `http://localhost:8080/lab.html`.

---

## Step 1 — Breaking Phase 1 (`jdbc`, No Redis) First (`phase2-presale-read-storm.js`)

**Workload:** Ramping to **1,500 RPS** (sustained 12s): **50%** `GET /api/v1/events` (50 events), **45%** `GET /api/v1/events/{id}`, **5%** `POST /api/v1/reservations` (writes).

| Run | Strategy | Reqs | RPS | Dropped Iters | p50 | p95 | p99 | Postgres Read DB Loads | Singleflight Coalesced |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `eb201d82` | **Phase 1: `jdbc`** *(No Redis)* | `23,613` | `1,072.7` | `2,488` *(400/400 VUs saturated)* | `118.6ms` | `462.1ms` | `998.0ms` | **`22,462`** | `0` |
| `74b2a8e5` | **Phase 2: `redis-aside`** | `23,277` | `1,056.0` | `2,824` | `167.3ms` | `766.4ms` | `1,271.3ms` | **`7,707`** *(-65.7%)* | `0` |
| `b71c2236` | **Phase 2: `redis-singleflight`** | `19,917` | `898.4` | `6,184` | **`53.0ms`** | `1,005.3ms` | `1,845.9ms` | **`1,273`** *(**-94.3%**)* | **`7,483`** |

- **Why Phase 1 `jdbc` Broke:** Even with single-query JDBC (`6–11ms` idle), 10 HikariCP connections saturated all 400 k6 VUs, dropped `2,488` iterations, and drove `p99` to `998ms` (`max = 2.28s`).
- **Real Tradeoff Exposed (`Write-Induced Cache Thrashing`):** In this 5%-write storm (~50 reservations/sec), `evictByTierId()` invalidated both `events/{id}` and `events:all` (~18 KB JSON for 50 events) **50 times per second** (`1,021–1,165` evictions).
  - `redis-singleflight` slashed Postgres read queries by **94.3%** (`22,462 → 1,273`) via `7,483` coalesced misses and cut median latency (`p50`) by **55%** (`118.6ms → 53.0ms`), **but** frequent write-triggered evictions caused `p95`/`p99` tail queuing on `CompletableFuture.join()` while rebuilding `events:all`.
- **Architectural Takeaway for Phase 3:**
  - During active flash sales, invalidating `events:all` on every reservation write thrashed the 50-event catalog cache (`b71c2236`). We updated `CatalogCacheManager.evictByTierId()` to invalidate **only `event:{id}`** and leave `events:all` on its 10s soft TTL + SWR:
    - **Warm-JVM `redis-singleflight` before fix (`52e895e7`):** `25,904` reqs, `1,174.7 RPS`, `p50=9.64ms`, `p95=84.64ms`, `p99=216.33ms`, `1,742` top SQL calls.
    - **Warm-JVM `jdbc` baseline (`6ffdedf8`):** `26,101` reqs, `1,185.7 RPS`, `p50=9.59ms`, `p95=56.67ms`, `p99=87.36ms`, **`24,753` top SQL calls** (`14.2×` Postgres load).
    - **Warm-JVM `redis-singleflight` after `events:all` fix (`2f5c5010`):** `25,856` reqs, `1,173.7 RPS`, **`p50=7.80ms`**, `p95=134.65ms`, `p99=263.21ms`, **`1,305` top SQL calls** (-25% fewer SQL calls, `staleServed=51`).
  - **Why Phase 3 Is Next:** Even with `events:all` spared, 5% writes still evict `event:{id}` ~59 times/sec, causing singleflight queuing (`4,609` coalesced misses on `event:{id}`). Separating static event metadata from **live `available_quantity`** in Phase 3's `redis-lua-gate` eliminates write-driven catalog invalidation completely.

---

## Step 2 — Cache Stampede / Thundering Herd (`phase2-cache-stampede.js`)

**Workload:** **200 concurrent VUs** reading `GET /api/v1/events/{id}` continuously for 15s while `POST /api/v1/admin/cache/flush` forces simultaneous hot-key expiry 4 times (`t = 2s, 5s, 8s, 11s`).

| Run | Strategy | Reqs | RPS | p50 | p95 | p99 | Cache Hits | Misses | **Postgres DB Loads** | Coalesced |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `15f0e025` | **`redis-aside`** | `69,036` | **`4,514.1`** | `19.0ms` | `48.6ms` | `80.1ms` | `68,840` | `126` | **`126`** *(~25× per flush)* | `0` |
| `8e913c47` | **`redis-singleflight`** | `69,066` | **`4,299.4`** | **`14.1ms`** | `53.9ms` | `106.2ms` | `68,749` | `280` | **`5`** *(**1 per flush!**)* | **`275`** |

- **Result:** Under 200 concurrent readers and 4 forced cache flushes (1 initial load + 4 flushes), `redis-singleflight` reduced Postgres DB rebuilds by **25× (`126 → 5`)** — hitting the **theoretical minimum of 1 Postgres query per flush** while serving **4,300+ RPS** (`4×` Phase 1 `jdbc`'s `1,073 RPS` ceiling!).

---

## Step 3 — Cache Penetration Guard (`phase2-cache-penetration.js`)

**Workload:** **400 RPS** for 15s (`6,001` requests) querying 20 random non-existent event UUIDs (`99999999-...-0001`..`0020`, returning `404`).

| Run | Config | Reqs | RPS | p50 | p95 | p99 | Negative Hits | **Postgres DB Loads** |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `a35d8bb1` | **`negativeCacheEnabled=false`** | `6,002` | `399.9` | `5.22ms` | `9.22ms` | `18.68ms` | `0` | **`5,743`** |
| `8cff4d22` | **`negativeCacheEnabled=true`** | `6,002` | `400.0` | **`1.83ms`** | **`3.12ms`** | **`7.70ms`** | **`5,980`** | **`20`** *(1 per bogus ID!)* |

- **Result:** Caching missing-ID sentinels reduced Postgres queries by **287× (`5,743 → 20`)** and cut `p95` latency by **3× (`9.22ms → 3.12ms`)**.
