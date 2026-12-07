package com.hotseat.paymentgateway;

import com.hotseat.paymentgateway.PaymentModels.ChaosSettings;
import com.hotseat.paymentgateway.PaymentModels.ChaosUpdateRequest;
import com.hotseat.paymentgateway.PaymentModels.ChargeRecord;
import com.hotseat.paymentgateway.PaymentModels.GatewayStats;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collection;

@RestController
@RequestMapping("/admin")
@Tag(name = "2. Chaos & Admin", description = "Inject latency/errors/timeouts, inspect recorded charges, and reset state")
public class AdminChaosController {

    private final PaymentGatewayService paymentGatewayService;

    public AdminChaosController(PaymentGatewayService paymentGatewayService) {
        this.paymentGatewayService = paymentGatewayService;
    }

    @GetMapping("/chaos")
    public ChaosSettings getChaos() {
        return paymentGatewayService.getChaosSettings();
    }

    @PostMapping("/chaos")
    public ChaosSettings updateChaos(@RequestBody ChaosUpdateRequest request) {
        return paymentGatewayService.updateChaos(request);
    }

    @GetMapping("/charges")
    public Collection<ChargeRecord> listCharges() {
        return paymentGatewayService.listCharges();
    }

    @GetMapping("/stats")
    public GatewayStats stats() {
        return paymentGatewayService.stats();
    }

    @PostMapping("/reset")
    public ChaosSettings reset() {
        paymentGatewayService.reset();
        return paymentGatewayService.getChaosSettings();
    }
}
