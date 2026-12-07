package com.hotseat.booking;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;
import java.util.UUID;

public final class BookingModels {

    private BookingModels() {
    }

    public record CreateReservationRequest(
            @NotBlank String userId,
            @NotNull UUID tierId,
            @Min(1) @Max(10) int quantity
    ) {
    }

    public record ReservationResponse(
            UUID id,
            String userId,
            UUID tierId,
            int quantity,
            ReservationStatus status,
            Instant expiresAt,
            String paymentId,
            Instant createdAt
    ) {
    }
}
