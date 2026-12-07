package com.hotseat.booking;

import com.hotseat.booking.BookingModels.CreateReservationRequest;
import com.hotseat.booking.BookingModels.ReservationResponse;
import com.hotseat.config.HotSeatProperties;
import com.hotseat.config.NotFoundException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class BookingService {

    private final HotSeatProperties properties;
    private final Map<String, BookingStrategy> strategies;
    private final JdbcClient jdbcClient;

    public BookingService(
            HotSeatProperties properties,
            List<BookingStrategy> strategies,
            JdbcClient jdbcClient
    ) {
        this.properties = properties;
        this.strategies = strategies.stream()
                .collect(Collectors.toMap(BookingStrategy::strategyName, Function.identity()));
        this.jdbcClient = jdbcClient;
    }

    public ReservationResponse createReservation(CreateReservationRequest request, String idempotencyKey) {
        String strategyName = properties.booking().strategy();
        BookingStrategy strategy = strategies.get(strategyName);
        if (strategy == null) {
            throw new IllegalStateException("Unknown hotseat.booking.strategy: " + strategyName
                    + ". Available: " + strategies.keySet());
        }
        return strategy.reserve(request, idempotencyKey);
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
}
