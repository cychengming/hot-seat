package com.hotseat.catalog;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "events")
public class EventEntity {

    @Id
    private UUID id;

    @Column(nullable = false)
    private String name;

    @Column(name = "starts_at", nullable = false)
    private Instant startsAt;

    @Column(name = "sale_opens_at", nullable = false)
    private Instant saleOpensAt;

    @Column(nullable = false)
    private String status;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    // Phase 0 intentional N+1: LAZY collection accessed per-event in jpa-naive read mode
    @OneToMany(mappedBy = "event", fetch = FetchType.LAZY)
    @OrderBy("priceCents DESC")
    private List<TicketTierEntity> tiers = new ArrayList<>();

    protected EventEntity() {
    }

    public UUID getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public Instant getStartsAt() {
        return startsAt;
    }

    public Instant getSaleOpensAt() {
        return saleOpensAt;
    }

    public String getStatus() {
        return status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public List<TicketTierEntity> getTiers() {
        return tiers;
    }
}
