package com.hotseat.booking;

import com.hotseat.catalog.CatalogCacheManager;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Phase 1 Hold-Expiry Sweeper:
 * Multi-instance safe worker using SELECT ... FOR UPDATE SKIP LOCKED LIMIT 100
 * so multiple hotseat-api instances can concurrently release expired holds without double-restoring stock.
 */
@Component
public class HoldExpirySweeper {

    private static final Logger log = LoggerFactory.getLogger(HoldExpirySweeper.class);

    private final JdbcClient jdbcClient;
    private final CatalogCacheManager catalogCacheManager;
    private final Counter expiredCounter;

    public HoldExpirySweeper(
            JdbcClient jdbcClient,
            MeterRegistry meterRegistry,
            CatalogCacheManager catalogCacheManager
    ) {
        this.jdbcClient = jdbcClient;
        this.catalogCacheManager = catalogCacheManager;
        this.expiredCounter = Counter.builder("hotseat.sweeper.expired.total")
                .description("Number of expired reservations released back to inventory")
                .register(meterRegistry);
    }

    @Scheduled(fixedDelayString = "${hotseat.booking.sweeper-interval-ms:5000}")
    @Transactional
    public int sweepExpiredHolds() {
        List<ExpiredHold> expired = jdbcClient.sql("""
                        SELECT id, tier_id, quantity
                        FROM reservations
                        WHERE status IN ('HELD', 'PAYMENT_PENDING')
                          AND expires_at < now()
                        ORDER BY expires_at ASC
                        FOR UPDATE SKIP LOCKED
                        LIMIT 100
                        """)
                .query((rs, rowNum) -> new ExpiredHold(
                        rs.getObject("id", UUID.class),
                        rs.getObject("tier_id", UUID.class),
                        rs.getInt("quantity")
                ))
                .list();

        if (expired.isEmpty()) {
            return 0;
        }

        Instant now = Instant.now();
        Map<UUID, Integer> qtyToRestoreByTier = new LinkedHashMap<>();

        for (ExpiredHold hold : expired) {
            jdbcClient.sql("""
                            UPDATE reservations
                            SET status = 'EXPIRED', updated_at = :updatedAt
                            WHERE id = :id
                            """)
                    .param("updatedAt", Timestamp.from(now))
                    .param("id", hold.id())
                    .update();
            qtyToRestoreByTier.merge(hold.tierId(), hold.quantity(), Integer::sum);
        }

        // Lock ticket_tiers in deterministic UUID order to avoid cross-tier deadlocks
        qtyToRestoreByTier.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> jdbcClient.sql("""
                                UPDATE ticket_tiers
                                SET available_quantity = LEAST(total_quantity, available_quantity + :qty),
                                    version = version + 1
                                WHERE id = :tierId
                                """)
                        .param("qty", entry.getValue())
                        .param("tierId", entry.getKey())
                        .update());

        expiredCounter.increment(expired.size());
        qtyToRestoreByTier.keySet().forEach(catalogCacheManager::evictByTierId);
        log.info("HoldExpirySweeper expired {} reservations and restored stock across {} tier(s)",
                expired.size(), qtyToRestoreByTier.size());
        return expired.size();
    }

    private record ExpiredHold(UUID id, UUID tierId, int quantity) {
    }
}
