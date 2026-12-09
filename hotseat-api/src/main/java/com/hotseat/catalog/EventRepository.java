package com.hotseat.catalog;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface EventRepository extends JpaRepository<EventEntity, UUID> {

    @Query("""
            SELECT DISTINCT e
            FROM EventEntity e
            LEFT JOIN FETCH e.tiers t
            ORDER BY e.id ASC, t.priceCents DESC
            """)
    List<EventEntity> findAllWithTiers();

    @Query("""
            SELECT DISTINCT e
            FROM EventEntity e
            LEFT JOIN FETCH e.tiers t
            WHERE e.id = :eventId
            ORDER BY t.priceCents DESC
            """)
    Optional<EventEntity> findByIdWithTiers(@Param("eventId") UUID eventId);
}
