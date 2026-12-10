package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmAudit;

public interface PmAuditRepository extends JpaRepository<PmAudit, UUID> {

	List<PmAudit> findTop300ByOrganizationIdOrderByCreatedAtDesc(UUID organizationId);

	List<PmAudit> findTop300ByOrganizationIdAndProjectIdOrderByCreatedAtDesc(UUID organizationId, UUID projectId);

	List<PmAudit> findTop300ByOrganizationIdAndTaskIdOrderByCreatedAtDesc(UUID organizationId, UUID taskId);
}
