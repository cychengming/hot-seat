package com.hotseat.booking;

import com.hotseat.booking.BookingModels.CreateReservationRequest;
import com.hotseat.booking.BookingModels.ReservationResponse;
import com.hotseat.catalog.CatalogCacheManager;
import com.hotseat.config.NotFoundException;
import com.hotseat.config.RuntimeStrategyManager;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class BookingService {

    private final RuntimeStrategyManager strategyManager;
    private final Map<String, BookingStrategy> strategies;
    private final JdbcClient jdbcClient;
    private final IdempotencyService idempotencyService;
    private final CatalogCacheManager catalogCacheManager;

    public BookingService(
            RuntimeStrategyManager strategyManager,
            List<BookingStrategy> strategies,
            JdbcClient jdbcClient,
            IdempotencyService idempotencyService,
            CatalogCacheManager catalogCacheManager
    ) {
        this.strategyManager = strategyManager;
        this.strategies = strategies.stream()
                .collect(Collectors.toMap(BookingStrategy::strategyName, Function.identity()));
        this.jdbcClient = jdbcClient;
        this.idempotencyService = idempotencyService;
        this.catalogCacheManager = catalogCacheManager;
    }

    public static String canonicalReservePayload(CreateReservationRequest request) {
        return "POST:/api/v1/reservations:" + request.userId() + ":" + request.tierId() + ":" + request.quantity();
    }

    public ReservationResponse createReservation(CreateReservationRequest request, String idempotencyKey) {
        String strategyName = strategyManager.bookingStrategy();
        BookingStrategy strategy = strategies.get(strategyName);
        if (strategy == null) {
            throw new IllegalStateException("Unknown hotseat.booking.strategy: " + strategyName
                    + ". Available: " + strategies.keySet());
        }

        boolean enforceIdempotency = !"naive-read-modify-write".equals(strategyName)
                && idempotencyKey != null && !idempotencyKey.isBlank();

        if (enforceIdempotency) {
            String scope = "reserve:" + request.userId();
            String requestHash = idempotencyService.hashPayload(canonicalReservePayload(request));
            Optional<ReservationResponse> replay = idempotencyService.findReplay(
                    scope, idempotencyKey, requestHash, ReservationResponse.class);
            if (replay.isPresent()) {
                return replay.get();
            }

            try {
                ReservationResponse created = strategy.reserve(request, idempotencyKey);
                catalogCacheManager.evictByTierId(request.tierId());
                return created;
            } catch (DataIntegrityViolationException dupEx) {
                // Concurrent duplicate retry with the exact same (user_id, idempotency_key)
                Optional<ReservationResponse> concurrentReplay = idempotencyService.findReplay(
                        scope, idempotencyKey, requestHash, ReservationResponse.class);
                if (concurrentReplay.isPresent()) {
                    return concurrentReplay.get();
                }
                return findReservationByUserAndIdempotencyKey(request.userId(), idempotencyKey.trim())
                        .orElseThrow(() -> dupEx);
            }
        }

        ReservationResponse created = strategy.reserve(request, idempotencyKey);
        catalogCacheManager.evictByTierId(request.tierId());
        return created;
    }

    public ReservationResponse getReservation(UUID reservationId) {
        return jdbcClient.sql("""
                        SELECT id, user_id, tier_id, quantity, status, expires_at, payment_id, created_at
                        FROM reservations
                        WHERE id = :id
                        """)
                .param("id", reservationId)
                .query((rs, rowNum) -> new ReservationResponse(
                        rs.getObject("id", UUID.class),
                        rs.getString("user_id"),
                        rs.getObject("tier_id", UUID.class),
                        rs.getInt("quantity"),
                        ReservationStatus.valueOf(rs.getString("status")),
                        rs.getTimestamp("expires_at").toInstant(),
                        rs.getString("payment_id"),
                        rs.getTimestamp("created_at").toInstant()
                ))
                .optional()
                .orElseThrow(() -> new NotFoundException("Reservation not found: " + reservationId));
    }

    private Optional<ReservationResponse> findReservationByUserAndIdempotencyKey(String userId, String key) {
        return jdbcClient.sql("""
                        SELECT id, user_id, tier_id, quantity, status, expires_at, payment_id, created_at
                        FROM reservations
                        WHERE user_id = :userId AND idempotency_key = :key
                        """)
                .param("userId", userId)
                .param("key", key)
                .query((rs, rowNum) -> new ReservationResponse(
                        rs.getObject("id", UUID.class),
                        rs.getString("user_id"),
                        rs.getObject("tier_id", UUID.class),
                        rs.getInt("quantity"),
                        ReservationStatus.valueOf(rs.getString("status")),
                        rs.getTimestamp("expires_at").toInstant(),
                        rs.getString("payment_id"),
                        rs.getTimestamp("created_at").toInstant()
                ))
                .optional();
    }
}
