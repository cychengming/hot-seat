package com.hotseat.booking;

import com.hotseat.booking.BookingModels.CreateReservationRequest;
import com.hotseat.booking.BookingModels.ReservationResponse;

public interface BookingStrategy {

    String strategyName();

    ReservationResponse reserve(CreateReservationRequest request, String idempotencyKey);
}
