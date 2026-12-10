package com.crm.crm_backend.timeclock.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.timeclock.domain.PtoPolicy;

public interface PtoPolicyRepository extends JpaRepository<PtoPolicy, UUID> {

	List<PtoPolicy> findByOrganizationIdOrderBySortOrderAscNameAsc(UUID organizationId);

	Optional<PtoPolicy> findByIdAndOrganizationId(UUID id, UUID organizationId);

	boolean existsByOrganizationId(UUID organizationId);

	/** Practices that have policies (for the yearly job). */
	@org.springframework.data.jpa.repository.Query("select distinct p.organizationId from PtoPolicy p")
	List<UUID> organizations();
}
