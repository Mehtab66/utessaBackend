package com.crm.crm_backend.timeclock.infrastructure;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import com.crm.crm_backend.timeclock.domain.Holiday;

public interface HolidayRepository extends JpaRepository<Holiday, UUID> {

	List<Holiday> findByOrganizationIdOrderByHolidayDateAsc(UUID organizationId);

	List<Holiday> findByOrganizationIdAndHolidayDateBetweenOrderByHolidayDateAsc(UUID organizationId, LocalDate from, LocalDate to);

	Optional<Holiday> findByIdAndOrganizationId(UUID id, UUID organizationId);

	boolean existsByOrganizationIdAndHolidayDate(UUID organizationId, LocalDate day);

	/** Recurring holidays in any practice in [from, to] (for adding next year's). */
	List<Holiday> findByRecurringTrueAndHolidayDateBetween(LocalDate from, LocalDate to);

	@Query("select h from Holiday h where h.organizationId = :org and h.ruleKey = :rule and h.holidayDate between :from and :to")
	List<Holiday> findRule(@org.springframework.data.repository.query.Param("org") UUID org,
			@org.springframework.data.repository.query.Param("rule") String rule,
			@org.springframework.data.repository.query.Param("from") LocalDate from,
			@org.springframework.data.repository.query.Param("to") LocalDate to);
}
