package com.hotseat.admin;

import com.hotseat.config.HotSeatProperties;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin")
@Tag(name = "4. Admin & Scenario Control", description = "Inspect runtime strategy toggles and reset scenario inventory")
public class AdminScenarioController {

    public static final UUID FLASH_SALE_TIER_ID = UUID.fromString("10000000-0000-0000-0000-000000000001");

    private final JdbcClient jdbcClient;
    private final HotSeatProperties properties;

    public AdminScenarioController(JdbcClient jdbcClient, HotSeatProperties properties) {
        this.jdbcClient = jdbcClient;
        this.properties = properties;
    }

    @GetMapping("/config")
    public Map<String, Object> activeConfig() {
        return Map.of(
                "catalogReadMode", properties.catalog().readMode(),
                "bookingStrategy", properties.booking().strategy(),
                "txBoundary", properties.booking().txBoundary(),
                "holdTtlSeconds", properties.booking().holdTtlSeconds(),
                "virtualThreads", properties.threads().virtual()
        );
    }

    /**
     * Resets reservations, idempotency records, and restores all tier inventory between load-test drills.
     */
    @PostMapping("/reset-scenario")
    @Transactional
    public Map<String, Object> resetScenario(
            @RequestParam(name = "flashTierQty", defaultValue = "50") int flashTierQty
    ) {
        jdbcClient.sql("DELETE FROM reservations").update();
        jdbcClient.sql("DELETE FROM idempotency_records").update();
        jdbcClient.sql("UPDATE ticket_tiers SET available_quantity = total_quantity, version = 0").update();
        jdbcClient.sql("""
                        UPDATE ticket_tiers
                        SET total_quantity = :qty, available_quantity = :qty, version = 0
                        WHERE id = :tierId
                        """)
                .param("qty", flashTierQty)
                .param("tierId", FLASH_SALE_TIER_ID)
                .update();

        return Map.of(
                "status", "RESET_OK",
                "flashTierId", FLASH_SALE_TIER_ID,
                "flashTierQty", flashTierQty
        );
    }
}
