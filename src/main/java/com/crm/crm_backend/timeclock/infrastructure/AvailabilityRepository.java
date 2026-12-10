package com.crm.crm_backend.timeclock.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.timeclock.domain.Availability;

public interface AvailabilityRepository extends JpaRepository<Availability, UUID> {

	List<Availability> findByOrganizationIdOrderByWeekdayAscStartTimeAsc(UUID organizationId);

	List<Availability> findByOrganizationIdAndUserIdOrderByWeekdayAscStartTimeAsc(UUID organizationId, UUID userId);

	Optional<Availability> findByIdAndOrganizationId(UUID id, UUID organizationId);
}
