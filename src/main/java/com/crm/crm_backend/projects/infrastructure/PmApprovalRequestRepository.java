package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmApprovalRequest;

public interface PmApprovalRequestRepository extends JpaRepository<PmApprovalRequest, UUID> {
	List<PmApprovalRequest> findByOrganizationIdAndStatusOrderByCreatedAtDesc(UUID organizationId, String status);

	List<PmApprovalRequest> findByOrganizationIdOrderByCreatedAtDesc(UUID organizationId);

	Optional<PmApprovalRequest> findByIdAndOrganizationId(UUID id, UUID organizationId);

	boolean existsByOrganizationIdAndRuleIdAndTaskIdAndStatus(UUID organizationId, UUID ruleId, UUID taskId, String status);
}
