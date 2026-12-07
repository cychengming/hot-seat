package com.hotseat.paymentgateway;

import java.time.Instant;
import java.util.UUID;

public final class PaymentModels {

    private PaymentModels() {
    }

    public record ChargeRequest(
            UUID reservationId,
            String userId,
            long amountCents,
            String currency
    ) {
    }

    public record ChargeRecord(
            String chargeId,
            UUID reservationId,
            String userId,
            long amountCents,
            String currency,
            String status,
            String idempotencyKey,
            Instant createdAt
    ) {
        public ChargeRecord withStatus(String newStatus) {
            return new ChargeRecord(chargeId, reservationId, userId, amountCents, currency, newStatus, idempotencyKey, createdAt);
        }
    }

    public record RefundRequest(
            String chargeId,
            String reason
    ) {
    }

    public record RefundRecord(
            String refundId,
            String chargeId,
            UUID reservationId,
            long amountCents,
            String reason,
            String status,
            Instant createdAt
    ) {
    }

    public record WebhookPayload(
            String eventId,
            String eventType,
            String chargeId,
            UUID reservationId,
            long amountCents,
            Instant occurredAt
    ) {
    }

    public record ChaosSettings(
            int minLatencyMs,
            int maxLatencyMs,
            int p99SpikeMs,
            double timeoutRate,
            int timeoutSleepMs,
            double error5xxRate,
            int webhookDelayMs,
            double duplicateWebhookRate,
            boolean failAfterChargeBeforeResponse,
            String webhookUrl
    ) {
        public static ChaosSettings defaults() {
            return new ChaosSettings(
                    20,
                    50,
                    0,
                    0.0,
                    15000,
                    0.0,
                    0,
                    0.0,
                    false,
                    "http://localhost:8080/api/v1/webhooks/payments"
            );
        }
    }

    public record ChaosUpdateRequest(
            Integer minLatencyMs,
            Integer maxLatencyMs,
            Integer p99SpikeMs,
            Double timeoutRate,
            Integer timeoutSleepMs,
            Double error5xxRate,
            Integer webhookDelayMs,
            Double duplicateWebhookRate,
            Boolean failAfterChargeBeforeResponse,
            String webhookUrl
    ) {
    }

    public record GatewayStats(
            long totalCharges,
            long succeededCharges,
            long refundedCharges,
            long simulatedTimeouts,
            long simulated5xxErrors,
            long webhooksDispatched
    ) {
    }
}
