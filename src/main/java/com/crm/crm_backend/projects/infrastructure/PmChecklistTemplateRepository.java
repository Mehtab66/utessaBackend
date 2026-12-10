package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmChecklistTemplate;

public interface PmChecklistTemplateRepository extends JpaRepository<PmChecklistTemplate, UUID> {
	List<PmChecklistTemplate> findByOrganizationIdOrderByPositionAsc(UUID organizationId);
	List<PmChecklistTemplate> findByOrganizationIdAndActiveTrueOrderByPositionAsc(UUID organizationId);
	Optional<PmChecklistTemplate> findByIdAndOrganizationId(UUID id, UUID organizationId);
}
