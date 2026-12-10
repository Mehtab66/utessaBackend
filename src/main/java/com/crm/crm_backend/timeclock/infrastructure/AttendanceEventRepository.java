package com.crm.crm_backend.timeclock.infrastructure;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.timeclock.domain.AttendanceEvent;

public interface AttendanceEventRepository extends JpaRepository<AttendanceEvent, UUID> {

	Optional<AttendanceEvent> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<AttendanceEvent> findByOrganizationIdAndOccurredOnGreaterThanEqualOrderByOccurredOnDesc(UUID organizationId, LocalDate from);

	List<AttendanceEvent> findByOrganizationIdAndUserIdAndOccurredOnGreaterThanEqualOrderByOccurredOnDesc(UUID organizationId,
			UUID userId, LocalDate from);

	List<AttendanceEvent> findByOrganizationIdAndAutomaticTrueAndOccurredOnBetween(UUID organizationId, LocalDate from, LocalDate to);

	boolean existsByOrganizationIdAndRefKey(UUID organizationId, String refKey);
}
