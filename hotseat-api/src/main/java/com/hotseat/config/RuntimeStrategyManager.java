package com.hotseat.config;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Holds the active runtime strategy toggles initialized from HotSeatProperties.
 * Allows live A/B switching via /api/v1/admin/config without restarting the JVM.
 */
@Component
public class RuntimeStrategyManager {

    public static final Set<String> CATALOG_MODES = Set.of("jpa-naive", "jpa-fetch-join", "jdbc");
    public static final Set<String> BOOKING_STRATEGIES = Set.of(
            "naive-read-modify-write",
            "jpa-optimistic",
            "jdbc-pessimistic",
            "jdbc-atomic-update"
    );
    public static final Set<String> TX_BOUNDARIES = Set.of("hold-tx-during-payment", "split-tx-with-hold");

    private final AtomicReference<String> catalogReadMode;
    private final AtomicReference<String> bookingStrategy;
    private final AtomicReference<String> txBoundary;
    private final AtomicLong holdTtlSeconds;
    private final boolean virtualThreads;
    private final String phaseTag;

    public RuntimeStrategyManager(HotSeatProperties properties) {
        this.catalogReadMode = new AtomicReference<>(properties.catalog().readMode());
        this.bookingStrategy = new AtomicReference<>(properties.booking().strategy());
        this.txBoundary = new AtomicReference<>(properties.booking().txBoundary());
        this.holdTtlSeconds = new AtomicLong(properties.booking().holdTtlSeconds());
        this.virtualThreads = properties.threads().virtual();
        this.phaseTag = (properties.lab() != null && properties.lab().phaseTag() != null && !properties.lab().phaseTag().isBlank())
                ? properties.lab().phaseTag()
                : "phase-1";
    }

    public String catalogReadMode() {
        return catalogReadMode.get();
    }

    public String bookingStrategy() {
        return bookingStrategy.get();
    }

    public String txBoundary() {
        return txBoundary.get();
    }

    public long holdTtlSeconds() {
        return holdTtlSeconds.get();
    }

    public boolean virtualThreads() {
        return virtualThreads;
    }

    public String phaseTag() {
        return phaseTag;
    }

    public Map<String, Object> update(
            String newCatalogReadMode,
            String newBookingStrategy,
            String newTxBoundary,
            Long newHoldTtlSeconds
    ) {
        if (newCatalogReadMode != null && !newCatalogReadMode.isBlank()) {
            if (!CATALOG_MODES.contains(newCatalogReadMode)) {
                throw new IllegalArgumentException("Invalid catalogReadMode: " + newCatalogReadMode
                        + ". Allowed: " + CATALOG_MODES);
            }
            catalogReadMode.set(newCatalogReadMode);
        }
        if (newBookingStrategy != null && !newBookingStrategy.isBlank()) {
            if (!BOOKING_STRATEGIES.contains(newBookingStrategy)) {
                throw new IllegalArgumentException("Invalid bookingStrategy: " + newBookingStrategy
                        + ". Allowed: " + BOOKING_STRATEGIES);
            }
            bookingStrategy.set(newBookingStrategy);
        }
        if (newTxBoundary != null && !newTxBoundary.isBlank()) {
            if (!TX_BOUNDARIES.contains(newTxBoundary)) {
                throw new IllegalArgumentException("Invalid txBoundary: " + newTxBoundary
                        + ". Allowed: " + TX_BOUNDARIES);
            }
            txBoundary.set(newTxBoundary);
        }
        if (newHoldTtlSeconds != null) {
            if (newHoldTtlSeconds < 2 || newHoldTtlSeconds > 3600) {
                throw new IllegalArgumentException("holdTtlSeconds must be between 2 and 3600");
            }
            holdTtlSeconds.set(newHoldTtlSeconds);
        }
        return snapshot();
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("phaseTag", phaseTag);
        map.put("catalogReadMode", catalogReadMode.get());
        map.put("bookingStrategy", bookingStrategy.get());
        map.put("txBoundary", txBoundary.get());
        map.put("holdTtlSeconds", holdTtlSeconds.get());
        map.put("virtualThreads", virtualThreads);
        return map;
    }
}
