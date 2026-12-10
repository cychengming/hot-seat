package com.hotseat.catalog;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotseat.catalog.CatalogModels.EventSummary;
import com.hotseat.config.RuntimeStrategyManager;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * Phase 2 Stampede- & Penetration-Proof Redis Strategy:
 * 1. Cache Penetration Guard: caches missing eventIds as negative envelopes when enabled.
 * 2. Stale-While-Revalidate (SWR): logical soft TTL + 3x physical Redis TTL refreshes expired hot keys asynchronously in the background.
 * 3. Singleflight + Redis Distributed Mutex: coalesces concurrent hard-miss threads in-JVM via CompletableFuture
 *    and coordinates cross-instance rebuilds with a short Redis SET NX lock so only 1 query hits Postgres!
 */
@Component
public class RedisSingleflightCatalogReadStrategy implements CatalogReadStrategy {

    private static final Logger log = LoggerFactory.getLogger(RedisSingleflightCatalogReadStrategy.class);
    private static final Duration MUTEX_TTL = Duration.ofSeconds(3);
    private static final int CROSS_NODE_POLL_ATTEMPTS = 5;
    private static final long CROSS_NODE_POLL_MS = 25L;

    private final CatalogCacheManager cacheManager;
    private final JdbcCatalogReadStrategy jdbcFallback;
    private final RuntimeStrategyManager strategyManager;
    private final ObjectMapper objectMapper;

    private final JavaType eventEnvelopeType;
    private final JavaType eventListEnvelopeType;

    private final Map<String, CompletableFuture<Object>> inFlightLoads = new ConcurrentHashMap<>();
    private final Map<String, Boolean> inFlightRefreshes = new ConcurrentHashMap<>();
    private final ExecutorService swrExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public RedisSingleflightCatalogReadStrategy(
            CatalogCacheManager cacheManager,
            JdbcCatalogReadStrategy jdbcFallback,
            RuntimeStrategyManager strategyManager,
            ObjectMapper objectMapper
    ) {
        this.cacheManager = cacheManager;
        this.jdbcFallback = jdbcFallback;
        this.strategyManager = strategyManager;
        this.objectMapper = objectMapper;
        this.eventEnvelopeType = objectMapper.getTypeFactory()
                .constructParametricType(CacheEnvelope.class, EventSummary.class);
        JavaType listType = objectMapper.getTypeFactory()
                .constructCollectionType(List.class, EventSummary.class);
        this.eventListEnvelopeType = objectMapper.getTypeFactory()
                .constructParametricType(CacheEnvelope.class, listType);
    }

    @Override
    public String mode() {
        return "redis-singleflight";
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<EventSummary> listEvents() {
        String key = CatalogCacheManager.SF_ALL_KEY;
        CacheEnvelope<List<EventSummary>> cached = readEnvelope(key, eventListEnvelopeType);
        if (cached != null && cached.data() != null) {
            cacheManager.recordHit();
            if (isLogicallyStale(cached)) {
                cacheManager.recordStaleServed();
                triggerAsyncRefresh(key, () -> loadAllAndStore(key));
            }
            return cached.data();
        }

        cacheManager.recordMiss();
        return (List<EventSummary>) runSingleflight(key, () -> {
            CacheEnvelope<List<EventSummary>> doubleChecked = readEnvelope(key, eventListEnvelopeType);
            if (doubleChecked != null && doubleChecked.data() != null) {
                return doubleChecked.data();
            }
            return rebuildWithDistributedLock(
                    key,
                    () -> readEnvelope(key, eventListEnvelopeType),
                    () -> loadAllAndStore(key)
            );
        });
    }

    @Override
    @SuppressWarnings("unchecked")
    public Optional<EventSummary> getEvent(UUID eventId) {
        String key = CatalogCacheManager.SF_EVENT_PREFIX + eventId;
        CacheEnvelope<EventSummary> cached = readEnvelope(key, eventEnvelopeType);
        if (cached != null) {
            if (cached.missing()) {
                cacheManager.recordNegativeHit();
                return Optional.empty();
            }
            if (cached.data() != null) {
                cacheManager.recordHit();
                if (isLogicallyStale(cached)) {
                    cacheManager.recordStaleServed();
                    triggerAsyncRefresh(key, () -> loadEventAndStore(eventId, key));
                }
                return Optional.of(cached.data());
            }
        }

        cacheManager.recordMiss();
        return (Optional<EventSummary>) runSingleflight(key, () -> {
            CacheEnvelope<EventSummary> doubleChecked = readEnvelope(key, eventEnvelopeType);
            if (doubleChecked != null) {
                if (doubleChecked.missing()) {
                    return Optional.empty();
                }
                if (doubleChecked.data() != null) {
                    return Optional.of(doubleChecked.data());
                }
            }
            return rebuildWithDistributedLock(
                    key,
                    () -> readEnvelope(key, eventEnvelopeType),
                    () -> loadEventAndStore(eventId, key)
            );
        });
    }

    private Object runSingleflight(String key, Supplier<Object> loader) {
        while (true) {
            CompletableFuture<Object> existing = inFlightLoads.get(key);
            if (existing != null) {
                cacheManager.recordSingleflightCoalesced();
                return existing.join();
            }

            CompletableFuture<Object> created = new CompletableFuture<>();
            if (inFlightLoads.putIfAbsent(key, created) == null) {
                try {
                    Object value = loader.get();
                    created.complete(value);
                    return value;
                } catch (Throwable ex) {
                    created.completeExceptionally(ex);
                    throw ex;
                } finally {
                    inFlightLoads.remove(key, created);
                }
            }
        }
    }

    private <T> T rebuildWithDistributedLock(
            String key,
            Supplier<CacheEnvelope<T>> cacheCheck,
            Supplier<T> dbAndStoreLoader
    ) {
        String lockKey = CatalogCacheManager.LOCK_PREFIX + key;
        String token = UUID.randomUUID().toString();
        boolean acquired = cacheManager.tryLock(lockKey, token, MUTEX_TTL);

        if (acquired) {
            try {
                // Re-check once after acquiring distributed lock in case previous holder just finished
                CacheEnvelope<T> afterLock = cacheCheck.get();
                if (afterLock != null) {
                    return unwrapEnvelopeValue(afterLock);
                }
                return dbAndStoreLoader.get();
            } finally {
                cacheManager.unlock(lockKey, token);
            }
        }

        // Another instance holds the Redis mutex — briefly wait for it to populate Redis
        for (int i = 0; i < CROSS_NODE_POLL_ATTEMPTS; i++) {
            sleepQuietly(CROSS_NODE_POLL_MS);
            CacheEnvelope<T> polled = cacheCheck.get();
            if (polled != null) {
                cacheManager.recordSingleflightCoalesced();
                return unwrapEnvelopeValue(polled);
            }
        }

        // Safe fallback if the remote lock holder failed or Redis is unreachable
        return dbAndStoreLoader.get();
    }

    @SuppressWarnings("unchecked")
    private <T> T unwrapEnvelopeValue(CacheEnvelope<T> envelope) {
        if (envelope.missing()) {
            return (T) Optional.empty();
        }
        if (envelope.data() instanceof EventSummary summary) {
            return (T) Optional.of(summary);
        }
        return envelope.data();
    }

    private List<EventSummary> loadAllAndStore(String key) {
        cacheManager.recordDbLoad();
        List<EventSummary> loaded = jdbcFallback.listEvents();
        long softTtlSec = strategyManager.cacheTtlSeconds();
        long softExpiry = System.currentTimeMillis() + (softTtlSec * 1000L);
        writeEnvelope(key, new CacheEnvelope<>(loaded, false, softExpiry), Duration.ofSeconds(softTtlSec * 3L));
        return loaded;
    }

    private Optional<EventSummary> loadEventAndStore(UUID eventId, String key) {
        cacheManager.recordDbLoad();
        Optional<EventSummary> loaded = jdbcFallback.getEvent(eventId);
        if (loaded.isPresent()) {
            long softTtlSec = strategyManager.cacheTtlSeconds();
            long softExpiry = System.currentTimeMillis() + (softTtlSec * 1000L);
            writeEnvelope(key, new CacheEnvelope<>(loaded.get(), false, softExpiry), Duration.ofSeconds(softTtlSec * 3L));
        } else if (strategyManager.negativeCacheEnabled()) {
            long negTtlSec = strategyManager.negativeTtlSeconds();
            long softExpiry = System.currentTimeMillis() + (negTtlSec * 1000L);
            writeEnvelope(key, new CacheEnvelope<>(null, true, softExpiry), Duration.ofSeconds(negTtlSec));
        }
        return loaded;
    }

    private void triggerAsyncRefresh(String key, Supplier<?> refresher) {
        if (inFlightRefreshes.putIfAbsent(key, Boolean.TRUE) != null) {
            return;
        }
        swrExecutor.submit(() -> {
            String lockKey = CatalogCacheManager.LOCK_PREFIX + "swr:" + key;
            String token = UUID.randomUUID().toString();
            try {
                if (cacheManager.tryLock(lockKey, token, MUTEX_TTL)) {
                    try {
                        refresher.get();
                    } finally {
                        cacheManager.unlock(lockKey, token);
                    }
                }
            } catch (Exception ex) {
                log.warn("Background SWR refresh failed for {}: {}", key, ex.getMessage());
            } finally {
                inFlightRefreshes.remove(key);
            }
        });
    }

    private boolean isLogicallyStale(CacheEnvelope<?> envelope) {
        return System.currentTimeMillis() > envelope.softExpiresAtEpochMs();
    }

    private <T> CacheEnvelope<T> readEnvelope(String key, JavaType javaType) {
        String raw = cacheManager.get(key);
        if (raw == null) {
            return null;
        }
        try {
            return objectMapper.readValue(raw, javaType);
        } catch (Exception ex) {
            log.warn("Failed to deserialize CacheEnvelope for {}: {}", key, ex.getMessage());
            return null;
        }
    }

    private void writeEnvelope(String key, CacheEnvelope<?> envelope, Duration physicalTtl) {
        try {
            String json = objectMapper.writeValueAsString(envelope);
            cacheManager.set(key, json, physicalTtl);
        } catch (Exception ex) {
            log.warn("Failed to serialize CacheEnvelope for {}: {}", key, ex.getMessage());
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @PreDestroy
    void shutdown() {
        swrExecutor.shutdownNow();
    }

    public record CacheEnvelope<T>(
            T data,
            boolean missing,
            long softExpiresAtEpochMs
    ) {
    }
}
