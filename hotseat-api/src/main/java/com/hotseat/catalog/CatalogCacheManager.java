package com.hotseat.catalog;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class CatalogCacheManager {

    private static final Logger log = LoggerFactory.getLogger(CatalogCacheManager.class);

    public static final String NULL_SENTINEL = "__NULL__";
    public static final String ASIDE_EVENT_PREFIX = "catalog:aside:event:";
    public static final String ASIDE_ALL_KEY = "catalog:aside:events:all";
    public static final String SF_EVENT_PREFIX = "catalog:sf:event:";
    public static final String SF_ALL_KEY = "catalog:sf:events:all";
    public static final String LOCK_PREFIX = "lock:catalog:";

    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class
    );

    private final StringRedisTemplate redisTemplate;
    private final JdbcClient jdbcClient;
    private final Map<UUID, UUID> tierToEventCache = new ConcurrentHashMap<>();

    private final Counter hitsCounter;
    private final Counter missesCounter;
    private final Counter negativeHitsCounter;
    private final Counter dbLoadsCounter;
    private final Counter singleflightCoalescedCounter;
    private final Counter staleServedCounter;
    private final Counter invalidationsCounter;

    public CatalogCacheManager(
            StringRedisTemplate redisTemplate,
            JdbcClient jdbcClient,
            MeterRegistry meterRegistry
    ) {
        this.redisTemplate = redisTemplate;
        this.jdbcClient = jdbcClient;

        this.hitsCounter = Counter.builder("hotseat.cache.hits")
                .description("Catalog cache hits")
                .register(meterRegistry);
        this.missesCounter = Counter.builder("hotseat.cache.misses")
                .description("Catalog cache misses")
                .register(meterRegistry);
        this.negativeHitsCounter = Counter.builder("hotseat.cache.negative.hits")
                .description("Catalog negative-cache sentinel hits (blocked DB penetration)")
                .register(meterRegistry);
        this.dbLoadsCounter = Counter.builder("hotseat.cache.db.loads")
                .description("PostgreSQL queries executed by Redis catalog strategies")
                .register(meterRegistry);
        this.singleflightCoalescedCounter = Counter.builder("hotseat.cache.singleflight.coalesced")
                .description("Concurrent requests coalesced onto an in-flight cache rebuild")
                .register(meterRegistry);
        this.staleServedCounter = Counter.builder("hotseat.cache.stale.served")
                .description("Stale-while-revalidate responses served while refreshing asynchronously")
                .register(meterRegistry);
        this.invalidationsCounter = Counter.builder("hotseat.cache.invalidations")
                .description("Catalog cache evictions triggered by inventory mutations")
                .register(meterRegistry);
    }

    public void recordHit() {
        hitsCounter.increment();
    }

    public void recordMiss() {
        missesCounter.increment();
    }

    public void recordNegativeHit() {
        negativeHitsCounter.increment();
    }

    public void recordDbLoad() {
        dbLoadsCounter.increment();
    }

    public void recordSingleflightCoalesced() {
        singleflightCoalescedCounter.increment();
    }

    public void recordStaleServed() {
        staleServedCounter.increment();
    }

    public String get(String key) {
        try {
            return redisTemplate.opsForValue().get(key);
        } catch (Exception ex) {
            log.warn("Redis GET failed for key {}: {}", key, ex.getMessage());
            return null;
        }
    }

    public void set(String key, String value, Duration ttl) {
        try {
            redisTemplate.opsForValue().set(key, value, ttl);
        } catch (Exception ex) {
            log.warn("Redis SET failed for key {}: {}", key, ex.getMessage());
        }
    }

    public boolean tryLock(String lockKey, String token, Duration ttl) {
        try {
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(lockKey, token, ttl);
            return Boolean.TRUE.equals(acquired);
        } catch (Exception ex) {
            log.warn("Redis tryLock failed for {}: {}", lockKey, ex.getMessage());
            return false;
        }
    }

    public void unlock(String lockKey, String token) {
        try {
            redisTemplate.execute(UNLOCK_SCRIPT, List.of(lockKey), token);
        } catch (Exception ex) {
            log.warn("Redis unlock failed for {}: {}", lockKey, ex.getMessage());
        }
    }

    public void evictByTierId(UUID tierId) {
        if (tierId == null) {
            return;
        }
        try {
            UUID eventId = tierToEventCache.computeIfAbsent(tierId, id ->
                    jdbcClient.sql("SELECT event_id FROM ticket_tiers WHERE id = :tierId")
                            .param("tierId", id)
                            .query(UUID.class)
                            .optional()
                            .orElse(null)
            );
            if (eventId != null) {
                // Evict only the specific event key; leave events:all on short TTL/SWR to prevent write-induced list thrashing
                redisTemplate.delete(List.of(
                        ASIDE_EVENT_PREFIX + eventId,
                        SF_EVENT_PREFIX + eventId
                ));
                invalidationsCounter.increment();
            }
        } catch (Exception ex) {
            log.warn("Redis cache eviction failed for tierId={}: {}", tierId, ex.getMessage());
        }
    }

    public long evictAll() {
        try {
            Set<String> keys = redisTemplate.keys("catalog:*");
            if (keys == null || keys.isEmpty()) {
                return 0L;
            }
            Long deleted = redisTemplate.delete(keys);
            invalidationsCounter.increment();
            return deleted != null ? deleted : 0L;
        } catch (Exception ex) {
            log.warn("Redis evictAll failed: {}", ex.getMessage());
            return 0L;
        }
    }

    public Map<String, Object> stats() {
        double hits = hitsCounter.count();
        double negHits = negativeHitsCounter.count();
        double misses = missesCounter.count();
        double totalLookups = hits + negHits + misses;
        double hitRatioPct = totalLookups > 0.0
                ? Math.round(((hits + negHits) / totalLookups) * 10000.0) / 100.0
                : 0.0;

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("hits", (long) hits);
        map.put("negativeHits", (long) negHits);
        map.put("misses", (long) misses);
        map.put("dbLoads", (long) dbLoadsCounter.count());
        map.put("singleflightCoalesced", (long) singleflightCoalescedCounter.count());
        map.put("staleServed", (long) staleServedCounter.count());
        map.put("invalidations", (long) invalidationsCounter.count());
        map.put("hitRatioPct", hitRatioPct);
        return map;
    }
}
