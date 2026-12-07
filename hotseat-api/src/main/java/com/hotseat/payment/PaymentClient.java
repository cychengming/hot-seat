package com.hotseat.payment;

import com.hotseat.config.HotSeatProperties;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

@Component
public class PaymentClient {

    private final RestClient restClient;

    public PaymentClient(RestClient.Builder restClientBuilder, HotSeatProperties properties) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(properties.payment().connectTimeoutMs()))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofMillis(properties.payment().readTimeoutMs()));

        this.restClient = restClientBuilder
                .baseUrl(properties.payment().baseUrl())
                .requestFactory(requestFactory)
                .build();
    }

    public ChargeResponse charge(ChargeRequest request, String idempotencyKey) {
        RestClient.RequestBodySpec spec = restClient.post()
                .uri("/charges")
                .body(request);
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            spec = spec.header("Idempotency-Key", idempotencyKey);
        }
        return spec.retrieve().body(ChargeResponse.class);
    }

    public record ChargeRequest(
            UUID reservationId,
            String userId,
            long amountCents,
            String currency
    ) {
    }

    public record ChargeResponse(
            String chargeId,
            UUID reservationId,
            String userId,
            long amountCents,
            String currency,
            String status,
            Instant createdAt
    ) {
    }
}
