package com.hotseat.catalog;

import com.hotseat.catalog.CatalogModels.EventSummary;
import com.hotseat.catalog.CatalogModels.TierSummary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Phase 1 JdbcClient single-query read strategy: fetches events + tiers in 1 SQL LEFT JOIN
 * with zero Hibernate entity hydration, proxy, or persistence-context overhead.
 */
@Component
public class JdbcCatalogReadStrategy implements CatalogReadStrategy {

    private final JdbcClient jdbcClient;

    public JdbcCatalogReadStrategy(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Override
    public String mode() {
        return "jdbc";
    }

    @Override
    @Transactional(readOnly = true)
    public List<EventSummary> listEvents() {
        return jdbcClient.sql("""
                        SELECT
                            e.id             AS event_id,
                            e.name           AS event_name,
                            e.starts_at      AS starts_at,
                            e.sale_opens_at  AS sale_opens_at,
                            e.status         AS event_status,
                            t.id             AS tier_id,
                            t.name           AS tier_name,
                            t.price_cents    AS price_cents,
                            t.total_quantity AS total_quantity,
                            t.available_quantity AS available_quantity,
                            t.allocation_mode AS allocation_mode
                        FROM events e
                        LEFT JOIN ticket_tiers t ON t.event_id = e.id
                        ORDER BY e.id ASC, t.price_cents DESC
                        """)
                .query(this::extractEvents);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<EventSummary> getEvent(UUID eventId) {
        List<EventSummary> results = jdbcClient.sql("""
                        SELECT
                            e.id             AS event_id,
                            e.name           AS event_name,
                            e.starts_at      AS starts_at,
                            e.sale_opens_at  AS sale_opens_at,
                            e.status         AS event_status,
                            t.id             AS tier_id,
                            t.name           AS tier_name,
                            t.price_cents    AS price_cents,
                            t.total_quantity AS total_quantity,
                            t.available_quantity AS available_quantity,
                            t.allocation_mode AS allocation_mode
                        FROM events e
                        LEFT JOIN ticket_tiers t ON t.event_id = e.id
                        WHERE e.id = :eventId
                        ORDER BY t.price_cents DESC
                        """)
                .param("eventId", eventId)
                .query(this::extractEvents);

        return results.isEmpty() ? Optional.empty() : Optional.of(results.getFirst());
    }

    private List<EventSummary> extractEvents(ResultSet rs) throws SQLException {
        Map<UUID, EventBuilder> byEventId = new LinkedHashMap<>();
        while (rs.next()) {
            UUID eventId = rs.getObject("event_id", UUID.class);
            EventBuilder builder = byEventId.computeIfAbsent(eventId, id -> {
                try {
                    return new EventBuilder(
                            id,
                            rs.getString("event_name"),
                            rs.getTimestamp("starts_at").toInstant(),
                            rs.getTimestamp("sale_opens_at").toInstant(),
                            rs.getString("event_status")
                    );
                } catch (SQLException ex) {
                    throw new RuntimeException(ex);
                }
            });

            UUID tierId = rs.getObject("tier_id", UUID.class);
            if (tierId != null) {
                builder.tiers.add(new TierSummary(
                        tierId,
                        rs.getString("tier_name"),
                        rs.getLong("price_cents"),
                        rs.getInt("total_quantity"),
                        rs.getInt("available_quantity"),
                        rs.getString("allocation_mode")
                ));
            }
        }
        return byEventId.values().stream()
                .map(b -> new EventSummary(b.id, b.name, b.startsAt, b.saleOpensAt, b.status, List.copyOf(b.tiers)))
                .toList();
    }

    private static final class EventBuilder {
        final UUID id;
        final String name;
        final Instant startsAt;
        final Instant saleOpensAt;
        final String status;
        final List<TierSummary> tiers = new ArrayList<>();

        EventBuilder(UUID id, String name, Instant startsAt, Instant saleOpensAt, String status) {
            this.id = id;
            this.name = name;
            this.startsAt = startsAt;
            this.saleOpensAt = saleOpensAt;
            this.status = status;
        }
    }
}
