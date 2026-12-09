package com.hotseat.catalog;

import com.hotseat.catalog.CatalogModels.EventSummary;
import com.hotseat.catalog.CatalogModels.TierSummary;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Phase 1 JPA fix for N+1: fetches events and their tiers in a single LEFT JOIN FETCH query
 * (51 SQL queries -> 1 SQL query).
 */
@Component
public class JpaFetchJoinCatalogReadStrategy implements CatalogReadStrategy {

    private final EventRepository eventRepository;

    public JpaFetchJoinCatalogReadStrategy(EventRepository eventRepository) {
        this.eventRepository = eventRepository;
    }

    @Override
    public String mode() {
        return "jpa-fetch-join";
    }

    @Override
    @Transactional(readOnly = true)
    public List<EventSummary> listEvents() {
        return eventRepository.findAllWithTiers()
                .stream()
                .map(this::toSummary)
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<EventSummary> getEvent(UUID eventId) {
        return eventRepository.findByIdWithTiers(eventId).map(this::toSummary);
    }

    private EventSummary toSummary(EventEntity event) {
        List<TierSummary> tiers = event.getTiers().stream()
                .map(t -> new TierSummary(
                        t.getId(),
                        t.getName(),
                        t.getPriceCents(),
                        t.getTotalQuantity(),
                        t.getAvailableQuantity(),
                        t.getAllocationMode()
                ))
                .toList();

        return new EventSummary(
                event.getId(),
                event.getName(),
                event.getStartsAt(),
                event.getSaleOpensAt(),
                event.getStatus(),
                tiers
        );
    }
}
