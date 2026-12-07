package com.hotseat.catalog;

import com.hotseat.catalog.CatalogModels.EventSummary;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CatalogReadStrategy {

    String mode();

    List<EventSummary> listEvents();

    Optional<EventSummary> getEvent(UUID eventId);
}
