package com.crm.crm_backend.marketing.infrastructure;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.marketing.domain.MktAutomationRun;

public interface MktAutomationRunRepository extends JpaRepository<MktAutomationRun, UUID> {

	Optional<MktAutomationRun> findByIdAndOrganizationId(UUID id, UUID organizationId);

	boolean existsByAutomationIdAndPatientIdAndRunKey(UUID automationId, UUID patientId, String runKey);

	List<MktAutomationRun> findTop200ByOrganizationIdAndAutomationIdOrderByCreatedAtDesc(UUID organizationId, UUID automationId);

	long countByOrganizationIdAndAutomationIdAndStatus(UUID organizationId, UUID automationId, String status);
}
