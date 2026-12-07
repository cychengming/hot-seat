package com.hotseat.payment;

import com.hotseat.booking.BookingModels.ReservationResponse;
import com.hotseat.booking.ReservationStatus;
import com.hotseat.config.HotSeatProperties;
import com.hotseat.config.NotFoundException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * Phase 0 intentional anti-pattern: hold-tx-during-payment.
 *
 * The @Transactional boundary wraps the synchronous HTTP call to mock-payment-gateway.
 * When payment latency spikes to 3000ms+, every checkout holds a HikariCP connection
 * idle for 3+ seconds, starving the 10-connection pool and breaking unrelated GET /events calls!
 */
@Service
public class CheckoutService {

    private final JdbcClient jdbcClient;
    private final PaymentClient paymentClient;
    private final HotSeatProperties properties;

    public CheckoutService(JdbcClient jdbcClient, PaymentClient paymentClient, HotSeatProperties properties) {
        this.jdbcClient = jdbcClient;
        this.paymentClient = paymentClient;
        this.properties = properties;
    }

    @Transactional
    public ReservationResponse checkout(UUID reservationId, String idempotencyKey) {
        String boundary = properties.booking().txBoundary();
        if (!"hold-tx-during-payment".equals(boundary)) {
            throw new IllegalStateException("Unsupported Phase 0 tx-boundary: " + boundary
                    + " (split-tx-with-hold is introduced in Phase 1)");
        }

        ReservationRow row = jdbcClient.sql("""
                        SELECT r.id, r.user_id, r.tier_id, r.quantity, r.status, r.expires_at, r.created_at,
                               t.price_cents
                        FROM reservations r
                        JOIN ticket_tiers t ON t.id = r.tier_id
                        WHERE r.id = :id
                        """)
                .param("id", reservationId)
                .query((rs, rowNum) -> new ReservationRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("user_id"),
                        rs.getObject("tier_id", UUID.class),
                        rs.getInt("quantity"),
                        ReservationStatus.valueOf(rs.getString("status")),
                        rs.getTimestamp("expires_at").toInstant(),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getLong("price_cents")
                ))
                .optional()
                .orElseThrow(() -> new NotFoundException("Reservation not found: " + reservationId));

        if (row.status() != ReservationStatus.HELD) {
            throw new IllegalStateException("Reservation " + reservationId + " cannot be checked out from status " + row.status());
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

        // Phase 0 bug: external HTTP I/O executed INSIDE an open database transaction!
        // Also intentionally does NOT forward idempotencyKey yet (added in Phase 1).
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

    private record ReservationRow(
            UUID id,
            String userId,
            UUID tierId,
            int quantity,
            ReservationStatus status,
            Instant expiresAt,
            Instant createdAt,
            long priceCents
    ) {
    }
}
