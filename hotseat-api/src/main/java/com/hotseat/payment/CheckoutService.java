package com.hotseat.payment;

import com.hotseat.booking.BookingModels.ReservationResponse;
import com.hotseat.booking.IdempotencyService;
import com.hotseat.booking.ReservationStatus;
import com.hotseat.catalog.CatalogCacheManager;
import com.hotseat.config.NotFoundException;
import com.hotseat.config.RuntimeStrategyManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Supports two runtime transaction-boundary modes for A/B benchmarking:
 * 1. hold-tx-during-payment (Phase 0 anti-pattern): holds DB connection across synchronous HTTP payment call.
 * 2. split-tx-with-hold (Phase 1 fix): TX1 marks PAYMENT_PENDING (<3ms) -> HTTP charge outside any TX -> TX2 confirms (<3ms).
 */
@Service
public class CheckoutService {

    private static final Logger log = LoggerFactory.getLogger(CheckoutService.class);

    private final JdbcClient jdbcClient;
    private final PaymentClient paymentClient;
    private final RuntimeStrategyManager strategyManager;
    private final IdempotencyService idempotencyService;
    private final CatalogCacheManager catalogCacheManager;
    private final TransactionTemplate txTemplate;

    public CheckoutService(
            JdbcClient jdbcClient,
            PaymentClient paymentClient,
            RuntimeStrategyManager strategyManager,
            IdempotencyService idempotencyService,
            CatalogCacheManager catalogCacheManager,
            PlatformTransactionManager txManager
    ) {
        this.jdbcClient = jdbcClient;
        this.paymentClient = paymentClient;
        this.strategyManager = strategyManager;
        this.idempotencyService = idempotencyService;
        this.catalogCacheManager = catalogCacheManager;
        this.txTemplate = new TransactionTemplate(txManager);
    }

    public ReservationResponse checkout(UUID reservationId, String idempotencyKey) {
        String boundary = strategyManager.txBoundary();
        if ("hold-tx-during-payment".equals(boundary)) {
            return txTemplate.execute(status -> checkoutHoldingTransaction(reservationId));
        }
        if ("split-tx-with-hold".equals(boundary)) {
            return checkoutSplitTransaction(reservationId, idempotencyKey);
        }
        throw new IllegalStateException("Unknown hotseat.booking.tx-boundary: " + boundary);
    }

    /**
     * Phase 0 intentional anti-pattern: wraps the external HTTP call inside one DB transaction.
     */
    private ReservationResponse checkoutHoldingTransaction(UUID reservationId) {
        ReservationRow row = loadReservation(reservationId, false);

        if (row.status() != ReservationStatus.HELD) {
            throw new IllegalStateException("Reservation " + reservationId
                    + " cannot be checked out from status " + row.status());
        }

        Instant now = Instant.now();
        jdbcClient.sql("""
                        UPDATE reservations
                        SET status = :status, updated_at = :updatedAt
                        WHERE id = :id
                        """)
                .param("status", ReservationStatus.PAYMENT_PENDING.name())
                .param("updatedAt", Timestamp.from(now))
                .param("id", reservationId)
                .update();

        long totalCents = row.priceCents() * row.quantity();
        PaymentClient.ChargeResponse charge = paymentClient.charge(
                new PaymentClient.ChargeRequest(reservationId, row.userId(), totalCents, "USD"),
                null
        );

        Instant confirmedAt = Instant.now();
        jdbcClient.sql("""
                        UPDATE reservations
                        SET status = :status, payment_id = :paymentId, updated_at = :updatedAt
                        WHERE id = :id
                        """)
                .param("status", ReservationStatus.CONFIRMED.name())
                .param("paymentId", charge.chargeId())
                .param("updatedAt", Timestamp.from(confirmedAt))
                .param("id", reservationId)
                .update();

        return new ReservationResponse(
                row.id(),
                row.userId(),
                row.tierId(),
                row.quantity(),
                ReservationStatus.CONFIRMED,
                row.expiresAt(),
                charge.chargeId(),
                row.createdAt()
        );
    }

    /**
     * Phase 1 split-tx-with-hold:
     * - Short TX #1: validate + transition HELD -> PAYMENT_PENDING, releasing the HikariCP connection immediately.
     * - External HTTP: call mock-payment-gateway OUTSIDE any DB transaction with a forwarded Idempotency-Key.
     * - Short TX #2: transition PAYMENT_PENDING -> CONFIRMED (or FAILED / REFUND_REQUIRED).
     */
    private ReservationResponse checkoutSplitTransaction(UUID reservationId, String idempotencyKey) {
        String cleanKey = (idempotencyKey != null && !idempotencyKey.isBlank()) ? idempotencyKey.trim() : null;
        String scope = "checkout:" + reservationId;
        String requestHash = idempotencyService.hashPayload("POST:/api/v1/reservations/" + reservationId + "/checkout");

        if (cleanKey != null) {
            Optional<ReservationResponse> replay = idempotencyService.findReplay(
                    scope, cleanKey, requestHash, ReservationResponse.class);
            if (replay.isPresent()) {
                return replay.get();
            }
        }

        // Short TX #1: lock reservation, validate expiry/status, mark PAYMENT_PENDING, commit & release DB connection
        PrepareResult prepared = txTemplate.execute(status -> {
            ReservationRow row = loadReservation(reservationId, true);

            if (row.status() == ReservationStatus.CONFIRMED) {
                return PrepareResult.alreadyConfirmed(new ReservationResponse(
                        row.id(), row.userId(), row.tierId(), row.quantity(),
                        ReservationStatus.CONFIRMED, row.expiresAt(), row.paymentId(), row.createdAt()
                ));
            }

            if (row.status() != ReservationStatus.HELD && row.status() != ReservationStatus.PAYMENT_PENDING) {
                throw new IllegalStateException("Reservation " + reservationId
                        + " cannot be checked out from status " + row.status());
            }

            Instant now = Instant.now();
            if (!row.expiresAt().isAfter(now)) {
                // Hold has already expired — transition to EXPIRED & release stock atomically
                jdbcClient.sql("""
                                UPDATE reservations
                                SET status = 'EXPIRED', updated_at = :updatedAt
                                WHERE id = :id
                                """)
                        .param("updatedAt", Timestamp.from(now))
                        .param("id", reservationId)
                        .update();
                jdbcClient.sql("""
                                UPDATE ticket_tiers
                                SET available_quantity = available_quantity + :qty,
                                    version = version + 1
                                WHERE id = :tierId
                                """)
                        .param("qty", row.quantity())
                        .param("tierId", row.tierId())
                        .update();
                catalogCacheManager.evictByTierId(row.tierId());
                return PrepareResult.expired();
            }

            if (row.status() == ReservationStatus.HELD) {
                jdbcClient.sql("""
                                UPDATE reservations
                                SET status = :status, updated_at = :updatedAt
                                WHERE id = :id
                                """)
                        .param("status", ReservationStatus.PAYMENT_PENDING.name())
                        .param("updatedAt", Timestamp.from(now))
                        .param("id", reservationId)
                        .update();
            }

            return PrepareResult.ready(row);
        });

        if (prepared.alreadyConfirmed() != null) {
            return prepared.alreadyConfirmed();
        }
        if (prepared.isExpired()) {
            throw new IllegalStateException("Reservation " + reservationId + " has expired");
        }

        ReservationRow row = prepared.row();
        long totalCents = row.priceCents() * row.quantity();
        // Always pass a deterministic idempotency key to the payment gateway so retries never double-charge!
        String gatewayIdemKey = cleanKey != null ? cleanKey : "checkout-" + reservationId;

        PaymentClient.ChargeResponse charge;
        try {
            // External network call executes with ZERO HikariCP connection held!
            charge = paymentClient.charge(
                    new PaymentClient.ChargeRequest(reservationId, row.userId(), totalCents, "USD"),
                    gatewayIdemKey
            );
        } catch (HttpClientErrorException declineEx) {
            // Explicit 4xx payment decline: safe to mark FAILED and release stock
            txTemplate.executeWithoutResult(status -> markFailedAndReleaseStock(reservationId));
            throw declineEx;
        } catch (RestClientException unknownOutcomeEx) {
            // Timeout or 5xx: payment may have succeeded remotely! Keep PAYMENT_PENDING so client can retry safely.
            log.warn("Payment call for reservation={} ended with unknown outcome ({}). Leaving PAYMENT_PENDING for safe retry.",
                    reservationId, unknownOutcomeEx.getMessage());
            throw unknownOutcomeEx;
        }

        // Short TX #2: finalize reservation status + persist idempotency record atomically
        return txTemplate.execute(status -> {
            ReservationRow locked = loadReservation(reservationId, true);
            Instant now = Instant.now();

            if (locked.status() == ReservationStatus.CONFIRMED) {
                return new ReservationResponse(
                        locked.id(), locked.userId(), locked.tierId(), locked.quantity(),
                        ReservationStatus.CONFIRMED, locked.expiresAt(), locked.paymentId(), locked.createdAt()
                );
            }

            if (locked.status() == ReservationStatus.EXPIRED) {
                // Hold expired while payment was in flight — mark REFUND_REQUIRED (Phase 4 Saga hook)
                log.warn("Late payment captured after expiry for reservation={} chargeId={}; marking REFUND_REQUIRED",
                        reservationId, charge.chargeId());
                jdbcClient.sql("""
                                UPDATE reservations
                                SET status = :status, payment_id = :paymentId, updated_at = :updatedAt
                                WHERE id = :id
                                """)
                        .param("status", ReservationStatus.REFUND_REQUIRED.name())
                        .param("paymentId", charge.chargeId())
                        .param("updatedAt", Timestamp.from(now))
                        .param("id", reservationId)
                        .update();

                ReservationResponse refundResp = new ReservationResponse(
                        locked.id(), locked.userId(), locked.tierId(), locked.quantity(),
                        ReservationStatus.REFUND_REQUIRED, locked.expiresAt(), charge.chargeId(), locked.createdAt()
                );
                if (cleanKey != null) {
                    idempotencyService.store(scope, cleanKey, requestHash, 200, refundResp);
                }
                return refundResp;
            }

            jdbcClient.sql("""
                            UPDATE reservations
                            SET status = :status, payment_id = :paymentId, updated_at = :updatedAt
                            WHERE id = :id
                            """)
                    .param("status", ReservationStatus.CONFIRMED.name())
                    .param("paymentId", charge.chargeId())
                    .param("updatedAt", Timestamp.from(now))
                    .param("id", reservationId)
                    .update();

            ReservationResponse confirmed = new ReservationResponse(
                    locked.id(),
                    locked.userId(),
                    locked.tierId(),
                    locked.quantity(),
                    ReservationStatus.CONFIRMED,
                    locked.expiresAt(),
                    charge.chargeId(),
                    locked.createdAt()
            );

            if (cleanKey != null) {
                idempotencyService.store(scope, cleanKey, requestHash, 200, confirmed);
            }
            return confirmed;
        });
    }

    private void markFailedAndReleaseStock(UUID reservationId) {
        ReservationRow locked = loadReservation(reservationId, true);
        if (locked.status() == ReservationStatus.PAYMENT_PENDING || locked.status() == ReservationStatus.HELD) {
            Instant now = Instant.now();
            jdbcClient.sql("""
                            UPDATE reservations
                            SET status = :status, updated_at = :updatedAt
                            WHERE id = :id
                            """)
                    .param("status", ReservationStatus.FAILED.name())
                    .param("updatedAt", Timestamp.from(now))
                    .param("id", reservationId)
                    .update();
            jdbcClient.sql("""
                            UPDATE ticket_tiers
                            SET available_quantity = available_quantity + :qty,
                                version = version + 1
                            WHERE id = :tierId
                            """)
                    .param("qty", locked.quantity())
                    .param("tierId", locked.tierId())
                    .update();
            catalogCacheManager.evictByTierId(locked.tierId());
        }
    }

    private ReservationRow loadReservation(UUID reservationId, boolean forUpdate) {
        String sql = """
                SELECT r.id, r.user_id, r.tier_id, r.quantity, r.status, r.expires_at, r.payment_id, r.created_at,
                       t.price_cents
                FROM reservations r
                JOIN ticket_tiers t ON t.id = r.tier_id
                WHERE r.id = :id
                """ + (forUpdate ? " FOR UPDATE OF r" : "");

        return jdbcClient.sql(sql)
                .param("id", reservationId)
                .query((rs, rowNum) -> new ReservationRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("user_id"),
                        rs.getObject("tier_id", UUID.class),
                        rs.getInt("quantity"),
                        ReservationStatus.valueOf(rs.getString("status")),
                        rs.getTimestamp("expires_at").toInstant(),
                        rs.getString("payment_id"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getLong("price_cents")
                ))
                .optional()
                .orElseThrow(() -> new NotFoundException("Reservation not found: " + reservationId));
    }

    private record PrepareResult(ReservationRow row, ReservationResponse alreadyConfirmed, boolean isExpired) {
        static PrepareResult ready(ReservationRow row) {
            return new PrepareResult(row, null, false);
        }

        static PrepareResult alreadyConfirmed(ReservationResponse response) {
            return new PrepareResult(null, response, false);
        }

        static PrepareResult expired() {
            return new PrepareResult(null, null, true);
        }
    }

    private record ReservationRow(
            UUID id,
            String userId,
            UUID tierId,
            int quantity,
            ReservationStatus status,
            Instant expiresAt,
            String paymentId,
            Instant createdAt,
            long priceCents
    ) {
    }
}
