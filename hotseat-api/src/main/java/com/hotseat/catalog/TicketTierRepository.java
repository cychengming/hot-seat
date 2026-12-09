package com.hotseat.catalog;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface TicketTierRepository extends JpaRepository<TicketTierEntity, UUID> {
}
