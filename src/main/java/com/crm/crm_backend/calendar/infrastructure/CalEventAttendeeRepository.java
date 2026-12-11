package com.crm.crm_backend.calendar.infrastructure;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.crm.crm_backend.calendar.domain.CalEventAttendee;

public interface CalEventAttendeeRepository extends JpaRepository<CalEventAttendee, UUID> {

	List<CalEventAttendee> findByEventIdOrderByOrganizerDescDisplayNameAsc(UUID eventId);

	List<CalEventAttendee> findByEventIdIn(Collection<UUID> eventIds);

	@Modifying
	@Query("delete from CalEventAttendee a where a.eventId = :event")
	int deleteByEventId(@Param("event") UUID eventId);
}
