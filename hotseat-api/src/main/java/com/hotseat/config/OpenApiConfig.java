package com.hotseat.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.tags.Tag;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI hotSeatOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("HotSeat API")
                        .version("v1")
                        .description("Hands-on system design lab: flash-sale & ticket booking service. "
                                + "Seeded Flash Event ID: 00000000-0000-0000-0000-000000000001 | "
                                + "Flash VIP Floor Tier ID: 10000000-0000-0000-0000-000000000001"))
                .tags(List.of(
                        new Tag().name("1. Catalog").description("Browse events and live tier availability"),
                        new Tag().name("2. Bookings & Checkout").description("Hold tickets, inspect reservation state, and trigger payment checkout"),
                        new Tag().name("3. Payment Webhooks").description("Async payment status callbacks from mock-payment-gateway"),
                        new Tag().name("4. Admin & Scenario Control").description("Inspect runtime strategy toggles and reset scenario inventory"),
                        new Tag().name("5. Lab Console API").description("k6 Docker runner, invariant audit, and chaos proxy")
                ));
    }
}
