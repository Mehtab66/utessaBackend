package com.crm.crm_backend.calendar.infrastructure;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.crm.crm_backend.calendar.domain.CalEvent;

public interface CalEventRepository extends JpaRepository<CalEvent, UUID> {

	Optional<CalEvent> findByCalendarIdAndProviderEventId(UUID calendarId, String providerEventId);

	List<CalEvent> findByCalendarIdAndRecurringEventId(UUID calendarId, String recurringEventId);

	/** The connection's events overlapping [from, to), only from the given (shown) calendars; deletes waiting for Google are hidden. */
	@Query("select e from CalEvent e where e.organizationId = :org and e.connectionId = :conn and e.calendarId in :cals"
			+ " and e.startsAt < :to and e.endsAt > :from and (e.writeAction is null or e.writeAction <> 'DELETE')"
			+ " order by e.startsAt asc")
	List<CalEvent> findInRange(@Param("org") UUID org, @Param("conn") UUID connectionId,
			@Param("cals") Collection<UUID> calendarIds, @Param("from") Instant from, @Param("to") Instant to);

	Optional<CalEvent> findByIdAndOrganizationIdAndConnectionId(UUID id, UUID organizationId, UUID connectionId);

	/** Writes the retry job should try now. */
	@Query("select e.id from CalEvent e where e.writeStatus = 'PENDING' and (e.nextWriteAt is null or e.nextWriteAt <= :now)")
	List<UUID> findDueWrites(@Param("now") Instant now);

	/** Meet links Google is still making (checked again by the job). */
	@Query("select e.id from CalEvent e where e.meetStatus = 'PENDING' and e.writeStatus = 'NONE'")
	List<UUID> findPendingMeet();

	/** Meetings linked to one CRM record (kind: patient, opportunity, referral, appointment), newest first. */
	@Query("select e from CalEvent e where e.organizationId = :org and (e.writeAction is null or e.writeAction <> 'DELETE')"
			+ " and ((:kind = 'patient' and e.patientId = :id) or (:kind = 'opportunity' and e.opportunityId = :id)"
			+ " or (:kind = 'referral' and e.referralId = :id) or (:kind = 'appointment' and e.appointmentId = :id))"
			+ " order by e.startsAt desc")
	List<CalEvent> findLinked(@Param("org") UUID org, @Param("kind") String kind, @Param("id") UUID id);

	/** Meetings of this connection whose change could not be saved to Google (bell alerts). */
	@Query("select e from CalEvent e where e.organizationId = :org and e.connectionId = :conn and e.writeStatus = 'FAILED'"
			+ " order by e.startsAt")
	List<CalEvent> findFailedWrites(@Param("org") UUID org, @Param("conn") UUID connectionId);

	@Query("select e.id from CalEvent e where e.calendarId = :cal")
	List<UUID> findIdsByCalendarId(@Param("cal") UUID calendarId);

	/** Rows in step with Google (a meeting still waiting to be sent is never treated as gone). */
	@Query("select e.id, e.providerEventId from CalEvent e where e.calendarId = :cal and e.writeStatus = 'NONE'")
	List<Object[]> findIdAndProviderIdByCalendarId(@Param("cal") UUID calendarId);

	@Modifying
	@Query("delete from CalEvent e where e.calendarId = :cal")
	int deleteByCalendarId(@Param("cal") UUID calendarId);

	@Modifying
	@Query("delete from CalEvent e where e.id in :ids")
	int deleteByIds(@Param("ids") Collection<UUID> ids);

	/** Retention: Google events that ended before the cut-off. */
	@Modifying
	@Query("delete from CalEvent e where e.endsAt < :cutoff and e.origin = 'GOOGLE'")
	int deleteEndedBefore(@Param("cutoff") Instant cutoff);
}
