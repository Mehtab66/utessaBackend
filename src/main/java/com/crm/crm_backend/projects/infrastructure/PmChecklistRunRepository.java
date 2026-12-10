package com.crm.crm_backend.projects.infrastructure;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmChecklistRun;

public interface PmChecklistRunRepository extends JpaRepository<PmChecklistRun, UUID> {
	List<PmChecklistRun> findByOrganizationIdAndRunDateOrderByCreatedAtAsc(UUID organizationId, LocalDate runDate);
	Optional<PmChecklistRun> findByTemplateIdAndRunDate(UUID templateId, LocalDate runDate);
	Optional<PmChecklistRun> findByIdAndOrganizationId(UUID id, UUID organizationId);
}
