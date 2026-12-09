package com.hotseat.booking;

import com.hotseat.booking.BookingModels.CreateReservationRequest;
import com.hotseat.booking.BookingModels.ReservationResponse;
import com.hotseat.catalog.TicketTierEntity;
import com.hotseat.catalog.TicketTierRepository;
import com.hotseat.config.ConcurrencyConflictException;
import com.hotseat.config.NotFoundException;
import com.hotseat.config.RuntimeStrategyManager;
import com.hotseat.config.SoldOutException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.persistence.OptimisticLockException;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Phase 1 JPA optimistic locking strategy:
 * Relies on @Version on TicketTierEntity + jittered retry loop.
 * Guarantees 0 oversells, but under extreme hot-key contention (500 VUs on 1 tier)
 * experiences high retry storms compared to jdbc-pessimistic and jdbc-atomic-update!
 */
@Component
public class JpaOptimisticBookingStrategy implements BookingStrategy {

    private static final int MAX_ATTEMPTS = 25;

    private final TicketTierRepository tierRepository;
    private final JdbcClient jdbcClient;
    private final RuntimeStrategyManager strategyManager;
    private final IdempotencyService idempotencyService;
    private final TransactionTemplate requiresNewTx;
    private final Counter retryCounter;
    private final Counter exhaustedCounter;

    public JpaOptimisticBookingStrategy(
            TicketTierRepository tierRepository,
            JdbcClient jdbcClient,
            RuntimeStrategyManager strategyManager,
            IdempotencyService idempotencyService,
            PlatformTransactionManager txManager,
            MeterRegistry meterRegistry
    ) {
        this.tierRepository = tierRepository;
        this.jdbcClient = jdbcClient;
        this.strategyManager = strategyManager;
        this.idempotencyService = idempotencyService;
        this.requiresNewTx = new TransactionTemplate(txManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.retryCounter = Counter.builder("hotseat.booking.optimistic.retries")
                .description("Number of optimistic lock retries during booking")
                .register(meterRegistry);
        this.exhaustedCounter = Counter.builder("hotseat.booking.optimistic.exhausted")
                .description("Number of bookings that exhausted optimistic lock retries")
                .register(meterRegistry);
    }

    @Override
    public String strategyName() {
        return "jpa-optimistic";
    }

    @Override
    public ReservationResponse reserve(CreateReservationRequest request, String idempotencyKey) {
        Throwable lastFailure = null;

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                return requiresNewTx.execute(status -> attemptReserve(request, idempotencyKey));
            } catch (ObjectOptimisticLockingFailureException | OptimisticLockException | CannotAcquireLockException ex) {
                lastFailure = ex;
                retryCounter.increment();
                if (attempt < MAX_ATTEMPTS) {
                    backoffWithJitter(attempt);
                }
            }
        }

        exhaustedCounter.increment();
        throw new ConcurrencyConflictException(
                "Optimistic lock retry storm exhausted after " + MAX_ATTEMPTS + " attempts for tier " + request.tierId(),
                lastFailure
        );
    }

    private ReservationResponse attemptReserve(CreateReservationRequest request, String idempotencyKey) {
        TicketTierEntity tier = tierRepository.findById(request.tierId())
                .orElseThrow(() -> new NotFoundException("Ticket tier not found: " + request.tierId()));

        if (tier.getAvailableQuantity() < request.quantity()) {
            throw new SoldOutException("Not enough tickets available for tier " + request.tierId()
                    + " (requested=" + request.quantity() + ", available=" + tier.getAvailableQuantity() + ")");
        }

        tier.setAvailableQuantity(tier.getAvailableQuantity() - request.quantity());
        // Flush immediately so @Version check fires BEFORE inserting the reservation row
        tierRepository.saveAndFlush(tier);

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

    private void backoffWithJitter(int attempt) {
        long baseMs = Math.min(120L, 5L * attempt);
        long jitterMs = ThreadLocalRandom.current().nextLong(0, 25L);
        try {
            Thread.sleep(baseMs + jitterMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
