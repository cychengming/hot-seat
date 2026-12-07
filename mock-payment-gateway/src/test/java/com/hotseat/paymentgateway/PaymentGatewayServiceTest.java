package com.hotseat.paymentgateway;

import com.hotseat.paymentgateway.PaymentModels.ChaosUpdateRequest;
import com.hotseat.paymentgateway.PaymentModels.ChargeRecord;
import com.hotseat.paymentgateway.PaymentModels.ChargeRequest;
import com.hotseat.paymentgateway.PaymentModels.RefundRecord;
import com.hotseat.paymentgateway.PaymentModels.RefundRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaymentGatewayServiceTest {

    private PaymentGatewayService service;

    @BeforeEach
    void setUp() {
        service = new PaymentGatewayService();
        service.updateChaos(new ChaosUpdateRequest(0, 0, 0, 0.0, 100, 0.0, 0, 0.0, false, null));
    }

    @Test
    void chargeSupportsIdempotencyKeyAndRefund() {
        UUID reservationId = UUID.randomUUID();
        ChargeRequest req = new ChargeRequest(reservationId, "user-1", 15000, "USD");

        ChargeRecord first = service.charge(req, "idem-123");
        ChargeRecord second = service.charge(req, "idem-123");

        assertThat(first.chargeId()).isEqualTo(second.chargeId());
        assertThat(service.stats().succeededCharges()).isEqualTo(1);

        RefundRecord refund = service.refund(new RefundRequest(first.chargeId(), "late-webhook"));
        assertThat(refund.status()).isEqualTo("REFUNDED");
        assertThat(service.stats().succeededCharges()).isEqualTo(0);
        assertThat(service.stats().refundedCharges()).isEqualTo(1);
    }

    @Test
    void failAfterChargeBeforeResponseRecordsChargeBeforeThrowing() {
        service.updateChaos(new ChaosUpdateRequest(0, 0, 0, 0.0, 100, 0.0, 0, 0.0, true, null));

        ChargeRequest req = new ChargeRequest(UUID.randomUUID(), "user-2", 9500, "USD");

        assertThatThrownBy(() -> service.charge(req, null))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(service.stats().succeededCharges()).isEqualTo(1);
    }
}
