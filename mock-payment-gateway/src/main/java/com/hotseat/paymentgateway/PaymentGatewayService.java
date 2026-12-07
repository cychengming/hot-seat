package com.hotseat.paymentgateway;

import com.hotseat.paymentgateway.PaymentModels.ChaosSettings;
import com.hotseat.paymentgateway.PaymentModels.ChaosUpdateRequest;
import com.hotseat.paymentgateway.PaymentModels.ChargeRecord;
import com.hotseat.paymentgateway.PaymentModels.ChargeRequest;
import com.hotseat.paymentgateway.PaymentModels.GatewayStats;
import com.hotseat.paymentgateway.PaymentModels.RefundRecord;
import com.hotseat.paymentgateway.PaymentModels.RefundRequest;
import com.hotseat.paymentgateway.PaymentModels.WebhookPayload;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class PaymentGatewayService {

    private static final Logger log = LoggerFactory.getLogger(PaymentGatewayService.class);

    private final AtomicReference<ChaosSettings> chaosSettings = new AtomicReference<>(ChaosSettings.defaults());
    private final Map<String, ChargeRecord> chargesById = new ConcurrentHashMap<>();
    private final Map<String, ChargeRecord> chargesByIdempotencyKey = new ConcurrentHashMap<>();
    private final Map<String, RefundRecord> refundsById = new ConcurrentHashMap<>();

    private final AtomicLong simulatedTimeouts = new AtomicLong();
    private final AtomicLong simulated5xxErrors = new AtomicLong();
    private final AtomicLong webhooksDispatched = new AtomicLong();

    private final ScheduledExecutorService webhookScheduler = Executors.newScheduledThreadPool(4);
    private final RestClient restClient = RestClient.create();

    public ChaosSettings getChaosSettings() {
        return chaosSettings.get();
    }

    public ChaosSettings updateChaos(ChaosUpdateRequest req) {
        return chaosSettings.updateAndGet(current -> new ChaosSettings(
                req.minLatencyMs() != null ? req.minLatencyMs() : current.minLatencyMs(),
                req.maxLatencyMs() != null ? req.maxLatencyMs() : current.maxLatencyMs(),
                req.p99SpikeMs() != null ? req.p99SpikeMs() : current.p99SpikeMs(),
                req.timeoutRate() != null ? req.timeoutRate() : current.timeoutRate(),
                req.timeoutSleepMs() != null ? req.timeoutSleepMs() : current.timeoutSleepMs(),
                req.error5xxRate() != null ? req.error5xxRate() : current.error5xxRate(),
                req.webhookDelayMs() != null ? req.webhookDelayMs() : current.webhookDelayMs(),
                req.duplicateWebhookRate() != null ? req.duplicateWebhookRate() : current.duplicateWebhookRate(),
                req.failAfterChargeBeforeResponse() != null
                        ? req.failAfterChargeBeforeResponse()
                        : current.failAfterChargeBeforeResponse(),
                req.webhookUrl() != null ? req.webhookUrl() : current.webhookUrl()
        ));
    }

    public void reset() {
        chargesById.clear();
        chargesByIdempotencyKey.clear();
        refundsById.clear();
        simulatedTimeouts.set(0);
        simulated5xxErrors.set(0);
        webhooksDispatched.set(0);
        chaosSettings.set(ChaosSettings.defaults());
        log.info("Reset mock-payment-gateway charges and chaos settings to defaults");
    }

    public ChargeRecord charge(ChargeRequest request, String idempotencyKey) {
        ChaosSettings chaos = chaosSettings.get();
        simulateLatency(chaos);

        if (shouldTrigger(chaos.error5xxRate())) {
            simulated5xxErrors.incrementAndGet();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Simulated payment gateway 502 error");
        }

        ChargeRecord record = createOrReuseCharge(request, idempotencyKey);

        if (chaos.webhookDelayMs() > 0 || chaos.duplicateWebhookRate() > 0.0) {
            scheduleWebhooks(record, chaos);
        }

        if (shouldTrigger(chaos.timeoutRate())) {
            simulatedTimeouts.incrementAndGet();
            log.warn("Simulating unknown-outcome timeout AFTER charging reservation={} chargeId={}",
                    request.reservationId(), record.chargeId());
            sleepQuietly(chaos.timeoutSleepMs());
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Simulated payment gateway timeout after charge");
        }

        if (chaos.failAfterChargeBeforeResponse()) {
            simulated5xxErrors.incrementAndGet();
            log.warn("Simulating 500 failure AFTER recording charge reservation={} chargeId={}",
                    request.reservationId(), record.chargeId());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Charge succeeded internally but response failed");
        }

        return record;
    }

    public RefundRecord refund(RefundRequest request) {
        ChargeRecord charge = chargesById.get(request.chargeId());
        if (charge == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Charge not found: " + request.chargeId());
        }

        ChargeRecord updated = charge.withStatus("REFUNDED");
        chargesById.put(charge.chargeId(), updated);
        if (charge.idempotencyKey() != null) {
            chargesByIdempotencyKey.put(charge.idempotencyKey(), updated);
        }

        RefundRecord refund = new RefundRecord(
                "re_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                charge.chargeId(),
                charge.reservationId(),
                charge.amountCents(),
                request.reason() != null ? request.reason() : "compensation",
                "REFUNDED",
                Instant.now()
        );
        refundsById.put(refund.refundId(), refund);
        return refund;
    }

    public Collection<ChargeRecord> listCharges() {
        return List.copyOf(chargesById.values());
    }

    public GatewayStats stats() {
        long succeeded = chargesById.values().stream().filter(c -> "SUCCEEDED".equals(c.status())).count();
        long refunded = chargesById.values().stream().filter(c -> "REFUNDED".equals(c.status())).count();
        return new GatewayStats(
                chargesById.size(),
                succeeded,
                refunded,
                simulatedTimeouts.get(),
                simulated5xxErrors.get(),
                webhooksDispatched.get()
        );
    }

    private ChargeRecord createOrReuseCharge(ChargeRequest request, String idempotencyKey) {
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            return chargesByIdempotencyKey.computeIfAbsent(idempotencyKey, key -> {
                ChargeRecord created = buildCharge(request, key);
                chargesById.put(created.chargeId(), created);
                return created;
            });
        }
        ChargeRecord created = buildCharge(request, null);
        chargesById.put(created.chargeId(), created);
        return created;
    }

    private ChargeRecord buildCharge(ChargeRequest request, String idempotencyKey) {
        String chargeId = "ch_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        return new ChargeRecord(
                chargeId,
                request.reservationId(),
                request.userId(),
                request.amountCents(),
                request.currency() != null ? request.currency() : "USD",
                "SUCCEEDED",
                idempotencyKey,
                Instant.now()
        );
    }

    private void scheduleWebhooks(ChargeRecord record, ChaosSettings chaos) {
        if (chaos.webhookUrl() == null || chaos.webhookUrl().isBlank()) {
            return;
        }
        int deliveries = 1;
        if (shouldTrigger(chaos.duplicateWebhookRate())) {
            deliveries = ThreadLocalRandom.current().nextInt(2, 4);
        }

        WebhookPayload payload = new WebhookPayload(
                "evt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                "payment.succeeded",
                record.chargeId(),
                record.reservationId(),
                record.amountCents(),
                Instant.now()
        );

        for (int i = 0; i < deliveries; i++) {
            long delayMs = Math.max(0, chaos.webhookDelayMs()) + (i * 250L);
            webhookScheduler.schedule(() -> sendWebhook(chaos.webhookUrl(), payload), delayMs, TimeUnit.MILLISECONDS);
        }
    }

    private void sendWebhook(String webhookUrl, WebhookPayload payload) {
        try {
            restClient.post()
                    .uri(webhookUrl)
                    .body(payload)
                    .retrieve()
                    .toBodilessEntity();
            webhooksDispatched.incrementAndGet();
        } catch (Exception ex) {
            log.warn("Webhook delivery to {} failed for chargeId={}: {}", webhookUrl, payload.chargeId(), ex.getMessage());
        }
    }

    private void simulateLatency(ChaosSettings chaos) {
        int min = Math.max(0, chaos.minLatencyMs());
        int max = Math.max(min, chaos.maxLatencyMs());
        long delay = (min == max) ? min : ThreadLocalRandom.current().nextLong(min, max + 1L);
        if (chaos.p99SpikeMs() > 0 && ThreadLocalRandom.current().nextDouble() < 0.01) {
            delay += chaos.p99SpikeMs();
        }
        if (delay > 0) {
            sleepQuietly(delay);
        }
    }

    private boolean shouldTrigger(double rate) {
        return rate > 0.0 && ThreadLocalRandom.current().nextDouble() < rate;
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @PreDestroy
    void shutdown() {
        webhookScheduler.shutdownNow();
    }
}
