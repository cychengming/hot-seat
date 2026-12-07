package com.hotseat.paymentgateway;

import com.hotseat.paymentgateway.PaymentModels.ChargeRecord;
import com.hotseat.paymentgateway.PaymentModels.ChargeRequest;
import com.hotseat.paymentgateway.PaymentModels.RefundRecord;
import com.hotseat.paymentgateway.PaymentModels.RefundRequest;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "1. Payments", description = "Create charges and issue compensating refunds")
public class PaymentController {

    private final PaymentGatewayService paymentGatewayService;

    public PaymentController(PaymentGatewayService paymentGatewayService) {
        this.paymentGatewayService = paymentGatewayService;
    }

    @PostMapping("/charges")
    @ResponseStatus(HttpStatus.CREATED)
    public ChargeRecord createCharge(
            @RequestBody ChargeRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        return paymentGatewayService.charge(request, idempotencyKey);
    }

    @PostMapping("/refunds")
    @ResponseStatus(HttpStatus.CREATED)
    public RefundRecord createRefund(@RequestBody RefundRequest request) {
        return paymentGatewayService.refund(request);
    }
}
