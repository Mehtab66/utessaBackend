package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmSlaPolicy;

public interface PmSlaPolicyRepository extends JpaRepository<PmSlaPolicy, UUID> {
	List<PmSlaPolicy> findByOrganizationIdOrderByPositionAsc(UUID organizationId);
	List<PmSlaPolicy> findByOrganizationIdAndActiveTrueOrderByPositionAsc(UUID organizationId);
	Optional<PmSlaPolicy> findByIdAndOrganizationId(UUID id, UUID organizationId);
}
