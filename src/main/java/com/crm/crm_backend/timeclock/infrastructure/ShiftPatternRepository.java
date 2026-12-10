package com.crm.crm_backend.timeclock.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import com.crm.crm_backend.timeclock.domain.ShiftPattern;

public interface ShiftPatternRepository extends JpaRepository<ShiftPattern, UUID> {

	List<ShiftPattern> findByOrganizationIdOrderByCreatedAtAsc(UUID organizationId);

	Optional<ShiftPattern> findByIdAndOrganizationId(UUID id, UUID organizationId);

	@Query("select distinct p.organizationId from ShiftPattern p")
	List<UUID> organizations();
}
