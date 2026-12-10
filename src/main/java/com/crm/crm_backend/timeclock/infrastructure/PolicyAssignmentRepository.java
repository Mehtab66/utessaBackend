package com.crm.crm_backend.timeclock.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.timeclock.domain.PolicyAssignment;

public interface PolicyAssignmentRepository extends JpaRepository<PolicyAssignment, UUID> {

	List<PolicyAssignment> findByOrganizationId(UUID organizationId);

	Optional<PolicyAssignment> findByOrganizationIdAndUserId(UUID organizationId, UUID userId);

	List<PolicyAssignment> findByOrganizationIdAndPolicyId(UUID organizationId, UUID policyId);
}
