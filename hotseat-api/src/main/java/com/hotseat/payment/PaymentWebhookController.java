package com.hotseat.payment;

import com.hotseat.booking.ReservationStatus;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Phase 0 basic webhook receiver (idempotency & Saga compensation are added in Phase 4).
 */
@RestController
@RequestMapping("/api/v1/webhooks")
@Tag(name = "3. Payment Webhooks", description = "Async payment status callbacks from mock-payment-gateway")
public class PaymentWebhookController {

    private static final Logger log = LoggerFactory.getLogger(PaymentWebhookController.class);

    private final JdbcClient jdbcClient;

    public PaymentWebhookController(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @PostMapping("/payments")
    @Transactional
    public ResponseEntity<Map<String, Object>> handlePaymentWebhook(@RequestBody PaymentWebhookPayload payload) {
        log.info("Received payment webhook eventId={} type={} reservationId={} chargeId={}",
                payload.eventId(), payload.eventType(), payload.reservationId(), payload.chargeId());

        if ("payment.succeeded".equals(payload.eventType()) && payload.reservationId() != null) {
            jdbcClient.sql("""
                            UPDATE reservations
                            SET status = :status, payment_id = :paymentId, updated_at = :updatedAt
                            WHERE id = :id AND status IN ('HELD', 'PAYMENT_PENDING')
                            """)
                    .param("status", ReservationStatus.CONFIRMED.name())
                    .param("paymentId", payload.chargeId())
                    .param("updatedAt", Timestamp.from(Instant.now()))
                    .param("id", payload.reservationId())
                    .update();
        }

        return ResponseEntity.ok(Map.of("received", true, "eventId", payload.eventId()));
    }

    public record PaymentWebhookPayload(
            String eventId,
            String eventType,
            String chargeId,
            UUID reservationId,
            long amountCents,
            Instant occurredAt
    ) {
    }
}
