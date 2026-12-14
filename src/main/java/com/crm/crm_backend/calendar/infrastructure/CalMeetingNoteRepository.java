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

import com.crm.crm_backend.calendar.domain.CalMeetingNote;

public interface CalMeetingNoteRepository extends JpaRepository<CalMeetingNote, UUID> {

	Optional<CalMeetingNote> findByEventId(UUID eventId);

	List<CalMeetingNote> findByEventIdIn(Collection<UUID> eventIds);

	/** Drafts ready for review, for the organizer's bell. */
	@Query("select n from CalMeetingNote n where n.organizationId = :org and n.status = 'DRAFT' and n.eventId in"
			+ " (select e.id from CalEvent e where e.createdByUserId = :user) order by n.updatedAt desc")
	List<CalMeetingNote> findDraftsFor(@Param("org") UUID org, @Param("user") UUID userId);

	/** Transcript text past its keep date is removed (the notes stay). */
	@Modifying
	@Query("update CalMeetingNote n set n.transcriptText = null, n.transcriptExpiresAt = null"
			+ " where n.transcriptText is not null and (n.transcriptExpiresAt is null or n.transcriptExpiresAt < :now)")
	int clearExpiredTranscripts(@Param("now") Instant now);
}
