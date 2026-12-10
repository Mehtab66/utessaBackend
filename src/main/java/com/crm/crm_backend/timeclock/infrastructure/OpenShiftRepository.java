package com.crm.crm_backend.timeclock.infrastructure;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.timeclock.domain.OpenShift;

public interface OpenShiftRepository extends JpaRepository<OpenShift, UUID> {

	Optional<OpenShift> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<OpenShift> findByOrganizationIdAndStartsAtGreaterThanEqualAndStartsAtLessThanOrderByStartsAtAsc(
			UUID organizationId, Instant from, Instant to);

	List<OpenShift> findByOrganizationIdAndStatusAndStartsAtGreaterThanEqualOrderByStartsAtAsc(UUID organizationId, String status, Instant from);
}
