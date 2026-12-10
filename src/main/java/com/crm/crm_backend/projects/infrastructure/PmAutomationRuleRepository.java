package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmAutomationRule;

public interface PmAutomationRuleRepository extends JpaRepository<PmAutomationRule, UUID> {
	List<PmAutomationRule> findByOrganizationIdOrderByPositionAsc(UUID organizationId);

	List<PmAutomationRule> findByOrganizationIdAndActiveTrueAndTriggerTypeOrderByPositionAsc(UUID organizationId, String triggerType);

	Optional<PmAutomationRule> findByIdAndOrganizationId(UUID id, UUID organizationId);

	int countByOrganizationId(UUID organizationId);
}
