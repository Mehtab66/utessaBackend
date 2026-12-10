package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmQueue;

public interface PmQueueRepository extends JpaRepository<PmQueue, UUID> {
	List<PmQueue> findByOrganizationIdOrderByPositionAsc(UUID organizationId);
	Optional<PmQueue> findByIdAndOrganizationId(UUID id, UUID organizationId);
	boolean existsByOrganizationIdAndNameIgnoreCase(UUID organizationId, String name);
}
