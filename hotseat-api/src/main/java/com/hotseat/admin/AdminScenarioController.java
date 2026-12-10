package com.hotseat.admin;

import com.hotseat.booking.HoldExpirySweeper;
import com.hotseat.catalog.CatalogCacheManager;
import com.hotseat.config.RuntimeStrategyManager;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin")
@Tag(name = "4. Admin & Scenario Control", description = "Inspect/switch runtime strategy toggles, manage Redis cache, sweep expired holds, and reset scenario inventory")
public class AdminScenarioController {

    public static final UUID FLASH_SALE_TIER_ID = UUID.fromString("10000000-0000-0000-0000-000000000001");

    private final JdbcClient jdbcClient;
    private final RuntimeStrategyManager strategyManager;
    private final HoldExpirySweeper holdExpirySweeper;
    private final CatalogCacheManager catalogCacheManager;

    public AdminScenarioController(
            JdbcClient jdbcClient,
            RuntimeStrategyManager strategyManager,
            HoldExpirySweeper holdExpirySweeper,
            CatalogCacheManager catalogCacheManager
    ) {
        this.jdbcClient = jdbcClient;
        this.strategyManager = strategyManager;
        this.holdExpirySweeper = holdExpirySweeper;
        this.catalogCacheManager = catalogCacheManager;
    }

    @GetMapping("/config")
    public Map<String, Object> activeConfig() {
        return strategyManager.snapshot();
    }

    @PostMapping("/config")
    public Map<String, Object> updateConfig(@RequestBody StrategyUpdateRequest request) {
        try {
            return strategyManager.update(
                    request.catalogReadMode(),
                    request.bookingStrategy(),
                    request.txBoundary(),
                    request.holdTtlSeconds(),
                    request.cacheTtlSeconds(),
                    request.negativeTtlSeconds(),
                    request.negativeCacheEnabled()
            );
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @GetMapping("/cache/stats")
    public Map<String, Object> cacheStats() {
        return catalogCacheManager.stats();
    }

    @PostMapping("/cache/flush")
    public Map<String, Object> flushCache() {
        long evicted = catalogCacheManager.evictAll();
        return Map.of("evictedKeys", evicted);
    }

    @PostMapping("/sweep-expired")
    public Map<String, Object> sweepExpired() {
        int expired = holdExpirySweeper.sweepExpiredHolds();
        return Map.of("expiredReleased", expired);
    }

    /**
     * Resets reservations, idempotency records, and restores all tier inventory between load-test drills.
     */
    @PostMapping("/reset-scenario")
    @Transactional
    public Map<String, Object> resetScenario(
            @RequestParam(name = "flashTierQty", defaultValue = "50") int flashTierQty
    ) {
        jdbcClient.sql("DELETE FROM reservations").update();
        jdbcClient.sql("DELETE FROM idempotency_records").update();
        jdbcClient.sql("UPDATE ticket_tiers SET available_quantity = total_quantity, version = 0").update();
        jdbcClient.sql("""
                        UPDATE ticket_tiers
                        SET total_quantity = :qty, available_quantity = :qty, version = 0
                        WHERE id = :tierId
                        """)
                .param("qty", flashTierQty)
                .param("tierId", FLASH_SALE_TIER_ID)
                .update();

        catalogCacheManager.evictAll();

        return Map.of(
                "status", "RESET_OK",
                "flashTierId", FLASH_SALE_TIER_ID,
                "flashTierQty", flashTierQty
        );
    }

    public record StrategyUpdateRequest(
            String catalogReadMode,
            String bookingStrategy,
            String txBoundary,
            Long holdTtlSeconds,
            Long cacheTtlSeconds,
            Long negativeTtlSeconds,
            Boolean negativeCacheEnabled
    ) {
    }
}
