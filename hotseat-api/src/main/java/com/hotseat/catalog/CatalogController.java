package com.hotseat.catalog;

import com.hotseat.catalog.CatalogModels.EventSummary;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/events")
public class CatalogController {

    private final CatalogService catalogService;

    public CatalogController(CatalogService catalogService) {
        this.catalogService = catalogService;
    }

    @GetMapping
    public List<EventSummary> listEvents() {
        return catalogService.listEvents();
    }

    @GetMapping("/{eventId}")
    public EventSummary getEvent(@PathVariable UUID eventId) {
        return catalogService.getEvent(eventId);
    }
}
