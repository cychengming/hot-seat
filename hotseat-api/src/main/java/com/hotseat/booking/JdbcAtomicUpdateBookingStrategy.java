package com.hotseat.booking;

import com.hotseat.booking.BookingModels.CreateReservationRequest;
import com.hotseat.booking.BookingModels.ReservationResponse;
import com.hotseat.config.NotFoundException;
import com.hotseat.config.RuntimeStrategyManager;
import com.hotseat.config.SoldOutException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * Phase 1 atomic SQL decrement strategy:
 * Reads, validates available_quantity >= :qty, and decrements inside a single UPDATE row lock.
 * Minimal lock hold time (1 round-trip instead of SELECT FOR UPDATE + UPDATE).
 */
@Component
public class JdbcAtomicUpdateBookingStrategy implements BookingStrategy {

    private final JdbcClient jdbcClient;
    private final RuntimeStrategyManager strategyManager;
    private final IdempotencyService idempotencyService;

    public JdbcAtomicUpdateBookingStrategy(
            JdbcClient jdbcClient,
            RuntimeStrategyManager strategyManager,
            IdempotencyService idempotencyService
    ) {
        this.jdbcClient = jdbcClient;
        this.strategyManager = strategyManager;
        this.idempotencyService = idempotencyService;
    }

    @Override
    public String strategyName() {
        return "jdbc-atomic-update";
    }

    @Override
    @Transactional
    public ReservationResponse reserve(CreateReservationRequest request, String idempotencyKey) {
        int updated = jdbcClient.sql("""
                        UPDATE ticket_tiers
                        SET available_quantity = available_quantity - :qty,
                            version = version + 1
                        WHERE id = :tierId
                          AND available_quantity >= :qty
                        """)
                .param("qty", request.quantity())
                .param("tierId", request.tierId())
                .update();

        if (updated == 0) {
            boolean exists = jdbcClient.sql("SELECT 1 FROM ticket_tiers WHERE id = :tierId")
                    .param("tierId", request.tierId())
                    .query(Integer.class)
                    .optional()
                    .isPresent();
            if (!exists) {
                throw new NotFoundException("Ticket tier not found: " + request.tierId());
            }
            throw new SoldOutException("Not enough tickets available for tier " + request.tierId());
        }

        return insertReservationAndIdempotency(request, idempotencyKey);
    }

    private ReservationResponse insertReservationAndIdempotency(CreateReservationRequest request, String idempotencyKey) {
        UUID reservationId = UUID.randomUUID();
        Instant now = Instant.now();
        Instant expiresAt = now.plusSeconds(strategyManager.holdTtlSeconds());
        String cleanKey = (idempotencyKey != null && !idempotencyKey.isBlank()) ? idempotencyKey.trim() : null;

        jdbcClient.sql("""
                        INSERT INTO reservations
                            (id, user_id, tier_id, quantity, status, expires_at, idempotency_key, created_at, updated_at)
                        VALUES
                            (:id, :userId, :tierId, :quantity, :status, :expiresAt, :idempotencyKey, :createdAt, :updatedAt)
                        """)
                .param("id", reservationId)
                .param("userId", request.userId())
                .param("tierId", request.tierId())
                .param("quantity", request.quantity())
                .param("status", ReservationStatus.HELD.name())
                .param("expiresAt", Timestamp.from(expiresAt))
                .param("idempotencyKey", cleanKey)
                .param("createdAt", Timestamp.from(now))
                .param("updatedAt", Timestamp.from(now))
                .update();

        ReservationResponse response = new ReservationResponse(
                reservationId,
                request.userId(),
                request.tierId(),
                request.quantity(),
                ReservationStatus.HELD,
                expiresAt,
                null,
                now
        );

        if (cleanKey != null) {
            String hash = idempotencyService.hashPayload(BookingService.canonicalReservePayload(request));
            idempotencyService.store("reserve:" + request.userId(), cleanKey, hash, 201, response);
        }
        return response;
    }
}
