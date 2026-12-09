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
 * Phase 0 intentional anti-pattern: classic check-then-act / read-modify-write race condition.
 *
 * Under PostgreSQL READ COMMITTED with no row lock (FOR UPDATE) and no atomic predicate:
 * 1. Concurrent transactions read the same stale available_quantity.
 * 2. Both pass the Java availability check and insert a HELD reservation.
 * 3. Both write back (staleAvailable - quantity), causing lost updates and overselling!
 */
@Component
public class NaiveReadModifyWriteBookingStrategy implements BookingStrategy {

    private final JdbcClient jdbcClient;
    private final RuntimeStrategyManager strategyManager;

    public NaiveReadModifyWriteBookingStrategy(JdbcClient jdbcClient, RuntimeStrategyManager strategyManager) {
        this.jdbcClient = jdbcClient;
        this.strategyManager = strategyManager;
    }

    @Override
    public String strategyName() {
        return "naive-read-modify-write";
    }

    @Override
    @Transactional
    public ReservationResponse reserve(CreateReservationRequest request, String idempotencyKey) {
        Integer available = jdbcClient.sql("""
                        SELECT available_quantity
                        FROM ticket_tiers
                        WHERE id = :tierId
                        """)
                .param("tierId", request.tierId())
                .query(Integer.class)
                .optional()
                .orElseThrow(() -> new NotFoundException("Ticket tier not found: " + request.tierId()));

        if (available < request.quantity()) {
            throw new SoldOutException("Not enough tickets available for tier " + request.tierId()
                    + " (requested=" + request.quantity() + ", available=" + available + ")");
        }

        UUID reservationId = UUID.randomUUID();
        Instant now = Instant.now();
        Instant expiresAt = now.plusSeconds(strategyManager.holdTtlSeconds());

        // Insert reservation first — creates a realistic read->write window before the naive UPDATE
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
                .param("idempotencyKey", idempotencyKey)
                .param("createdAt", Timestamp.from(now))
                .param("updatedAt", Timestamp.from(now))
                .update();

        int newAvailable = available - request.quantity();
        jdbcClient.sql("""
                        UPDATE ticket_tiers
                        SET available_quantity = :newAvailable
                        WHERE id = :tierId
                        """)
                .param("newAvailable", newAvailable)
                .param("tierId", request.tierId())
                .update();

        return new ReservationResponse(
                reservationId,
                request.userId(),
                request.tierId(),
                request.quantity(),
                ReservationStatus.HELD,
                expiresAt,
                null,
                now
        );
    }
}
