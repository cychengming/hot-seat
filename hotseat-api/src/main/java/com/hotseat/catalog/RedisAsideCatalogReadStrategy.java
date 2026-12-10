package com.hotseat.catalog;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotseat.catalog.CatalogModels.EventSummary;
import com.hotseat.config.RuntimeStrategyManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Phase 2 basic Redis Cache-Aside strategy:
 * - Fast path on warm hits.
 * - Optional negative caching (__NULL__ sentinel) for non-existent eventIds.
 * - Vulnerable to Cache Stampede (thundering herd) when a hot key expires/flushes
 *   under hundreds of concurrent readers (every miss hits PostgreSQL simultaneously!).
 */
@Component
public class RedisAsideCatalogReadStrategy implements CatalogReadStrategy {

    private static final Logger log = LoggerFactory.getLogger(RedisAsideCatalogReadStrategy.class);
    private static final TypeReference<List<EventSummary>> EVENT_LIST_TYPE = new TypeReference<>() {
    };

    private final CatalogCacheManager cacheManager;
    private final JdbcCatalogReadStrategy jdbcFallback;
    private final RuntimeStrategyManager strategyManager;
    private final ObjectMapper objectMapper;

    public RedisAsideCatalogReadStrategy(
            CatalogCacheManager cacheManager,
            JdbcCatalogReadStrategy jdbcFallback,
            RuntimeStrategyManager strategyManager,
            ObjectMapper objectMapper
    ) {
        this.cacheManager = cacheManager;
        this.jdbcFallback = jdbcFallback;
        this.strategyManager = strategyManager;
        this.objectMapper = objectMapper;
    }

    @Override
    public String mode() {
        return "redis-aside";
    }

    @Override
    public List<EventSummary> listEvents() {
        String key = CatalogCacheManager.ASIDE_ALL_KEY;
        String cached = cacheManager.get(key);
        if (cached != null) {
            try {
                List<EventSummary> parsed = objectMapper.readValue(cached, EVENT_LIST_TYPE);
                cacheManager.recordHit();
                return parsed;
            } catch (Exception ex) {
                log.warn("Failed to deserialize {} from Redis: {}", key, ex.getMessage());
            }
        }

        cacheManager.recordMiss();
        cacheManager.recordDbLoad();
        List<EventSummary> loaded = jdbcFallback.listEvents();
        try {
            String json = objectMapper.writeValueAsString(loaded);
            cacheManager.set(key, json, Duration.ofSeconds(strategyManager.cacheTtlSeconds()));
        } catch (Exception ex) {
            log.warn("Failed to cache {} in Redis: {}", key, ex.getMessage());
        }
        return loaded;
    }

    @Override
    public Optional<EventSummary> getEvent(UUID eventId) {
        String key = CatalogCacheManager.ASIDE_EVENT_PREFIX + eventId;
        String cached = cacheManager.get(key);
        if (cached != null) {
            if (CatalogCacheManager.NULL_SENTINEL.equals(cached)) {
                cacheManager.recordNegativeHit();
                return Optional.empty();
            }
            try {
                EventSummary parsed = objectMapper.readValue(cached, EventSummary.class);
                cacheManager.recordHit();
                return Optional.of(parsed);
            } catch (Exception ex) {
                log.warn("Failed to deserialize {} from Redis: {}", key, ex.getMessage());
            }
        }

        cacheManager.recordMiss();
        cacheManager.recordDbLoad();
        Optional<EventSummary> loaded = jdbcFallback.getEvent(eventId);
        if (loaded.isPresent()) {
            try {
                String json = objectMapper.writeValueAsString(loaded.get());
                cacheManager.set(key, json, Duration.ofSeconds(strategyManager.cacheTtlSeconds()));
            } catch (Exception ex) {
                log.warn("Failed to cache {} in Redis: {}", key, ex.getMessage());
            }
        } else if (strategyManager.negativeCacheEnabled()) {
            cacheManager.set(
                    key,
                    CatalogCacheManager.NULL_SENTINEL,
                    Duration.ofSeconds(strategyManager.negativeTtlSeconds())
            );
        }
        return loaded;
    }
}
