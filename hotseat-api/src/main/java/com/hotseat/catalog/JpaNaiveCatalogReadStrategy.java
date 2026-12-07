package com.hotseat.catalog;

import com.hotseat.catalog.CatalogModels.EventSummary;
import com.hotseat.catalog.CatalogModels.TierSummary;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Phase 0 intentional anti-pattern: loads all events in 1 query, then lazily triggers
 * 1 extra SELECT on ticket_tiers per event (1 + N queries total).
 */
@Component
public class JpaNaiveCatalogReadStrategy implements CatalogReadStrategy {

    private final EventRepository eventRepository;

    public JpaNaiveCatalogReadStrategy(EventRepository eventRepository) {
        this.eventRepository = eventRepository;
    }

    @Override
    public String mode() {
        return "jpa-naive";
    }

    @Override
    @Transactional(readOnly = true)
    public List<EventSummary> listEvents() {
        return eventRepository.findAll(Sort.by(Sort.Direction.ASC, "id"))
                .stream()
                .map(this::toSummary)
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<EventSummary> getEvent(UUID eventId) {
        return eventRepository.findById(eventId).map(this::toSummary);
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
