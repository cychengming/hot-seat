package com.hotseat.catalog;

import com.hotseat.catalog.CatalogModels.EventSummary;
import com.hotseat.config.NotFoundException;
import com.hotseat.config.RuntimeStrategyManager;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class CatalogService {

    private final RuntimeStrategyManager strategyManager;
    private final Map<String, CatalogReadStrategy> strategies;

    public CatalogService(RuntimeStrategyManager strategyManager, List<CatalogReadStrategy> strategies) {
        this.strategyManager = strategyManager;
        this.strategies = strategies.stream()
                .collect(Collectors.toMap(CatalogReadStrategy::mode, Function.identity()));
    }

    public List<EventSummary> listEvents() {
        return activeStrategy().listEvents();
    }

    public EventSummary getEvent(UUID eventId) {
        return activeStrategy().getEvent(eventId)
                .orElseThrow(() -> new NotFoundException("Event not found: " + eventId));
    }

    private CatalogReadStrategy activeStrategy() {
        String mode = strategyManager.catalogReadMode();
        CatalogReadStrategy strategy = strategies.get(mode);
        if (strategy == null) {
            throw new IllegalStateException("Unknown hotseat.catalog.read-mode: " + mode
                    + ". Available: " + strategies.keySet());
        }
        return strategy;
    }
}
