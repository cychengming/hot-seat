package com.hotseat.paymentgateway;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI paymentGatewayOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("HotSeat Mock Payment Gateway")
                        .version("v1")
                        .description("Flaky external payment provider with charges, refunds, and Chaos Control API."));
    }
}
