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
 * Phase 1 pessimistic locking strategy:
 * Acquires an explicit PostgreSQL row lock via SELECT ... FOR UPDATE before reading & updating.
 * Guarantees 0 oversells; holds the row lock across 2 round-trips (SELECT FOR UPDATE -> UPDATE).
 */
@Component
public class JdbcPessimisticBookingStrategy implements BookingStrategy {

    private final JdbcClient jdbcClient;
    private final RuntimeStrategyManager strategyManager;
    private final IdempotencyService idempotencyService;

    public JdbcPessimisticBookingStrategy(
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
        return "jdbc-pessimistic";
    }

    @Override
    @Transactional
    public ReservationResponse reserve(CreateReservationRequest request, String idempotencyKey) {
        Integer available = jdbcClient.sql("""
                        SELECT available_quantity
                        FROM ticket_tiers
                        WHERE id = :tierId
                        FOR UPDATE
                        """)
                .param("tierId", request.tierId())
                .query(Integer.class)
                .optional()
                .orElseThrow(() -> new NotFoundException("Ticket tier not found: " + request.tierId()));

        if (available < request.quantity()) {
            throw new SoldOutException("Not enough tickets available for tier " + request.tierId()
                    + " (requested=" + request.quantity() + ", available=" + available + ")");
        }

        jdbcClient.sql("""
                        UPDATE ticket_tiers
                        SET available_quantity = available_quantity - :qty,
                            version = version + 1
                        WHERE id = :tierId
                        """)
                .param("qty", request.quantity())
                .param("tierId", request.tierId())
                .update();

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
