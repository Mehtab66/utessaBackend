package com.crm.crm_backend.timeclock.infrastructure;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.crm.crm_backend.timeclock.domain.ScheduleShift;

public interface ScheduleShiftRepository extends JpaRepository<ScheduleShift, UUID> {

	Optional<ScheduleShift> findByIdAndOrganizationId(UUID id, UUID organizationId);

	/** Everyone's shifts that start in [from, to). */
	List<ScheduleShift> findByOrganizationIdAndStartsAtGreaterThanEqualAndStartsAtLessThanOrderByStartsAtAsc(
			UUID organizationId, Instant from, Instant to);

	/** One person's shifts that start in [from, to). */
	List<ScheduleShift> findByOrganizationIdAndUserIdAndStartsAtGreaterThanEqualAndStartsAtLessThanOrderByStartsAtAsc(
			UUID organizationId, UUID userId, Instant from, Instant to);

	List<ScheduleShift> findByOrganizationIdAndPatternIdAndStartsAtGreaterThan(UUID organizationId, UUID patternId, Instant from);

	/** Shifts in any practice that started in [from, to) (for the late check). */
	List<ScheduleShift> findByStartsAtGreaterThanEqualAndStartsAtLessThan(Instant from, Instant to);

	@Query("""
			select s from ScheduleShift s
			where s.organizationId = :org and s.userId = :user and s.startsAt < :to and s.endsAt > :from
			""")
	List<ScheduleShift> overlapping(@Param("org") UUID org, @Param("user") UUID user, @Param("from") Instant from, @Param("to") Instant to);
}
