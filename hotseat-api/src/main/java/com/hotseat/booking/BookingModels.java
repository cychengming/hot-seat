package com.hotseat.booking;

import io.swagger.v3.oas.annotations.media.Schema;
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
            @Schema(example = "alice") @NotBlank String userId,
            @Schema(example = "10000000-0000-0000-0000-000000000001") @NotNull UUID tierId,
            @Schema(example = "1") @Min(1) @Max(10) int quantity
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
