package com.hotseat.catalog;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class CatalogModels {

    private CatalogModels() {
    }

    public record TierSummary(
            UUID id,
            String name,
            long priceCents,
            int totalQuantity,
            int availableQuantity,
            String allocationMode
    ) {
    }

    public record EventSummary(
            UUID id,
            String name,
            Instant startsAt,
            Instant saleOpensAt,
            String status,
            List<TierSummary> tiers
    ) {
    }
}
