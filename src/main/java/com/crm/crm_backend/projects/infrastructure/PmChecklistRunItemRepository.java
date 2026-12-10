package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmChecklistRunItem;

public interface PmChecklistRunItemRepository extends JpaRepository<PmChecklistRunItem, UUID> {
	List<PmChecklistRunItem> findByRunIdOrderByPositionAsc(UUID runId);
	List<PmChecklistRunItem> findByRunIdIn(java.util.Collection<UUID> runIds);
	Optional<PmChecklistRunItem> findByIdAndOrganizationId(UUID id, UUID organizationId);
}
