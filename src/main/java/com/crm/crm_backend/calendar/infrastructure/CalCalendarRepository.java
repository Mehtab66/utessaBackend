package com.crm.crm_backend.calendar.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import java.time.Instant;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.calendar.domain.CalCalendar;

public interface CalCalendarRepository extends JpaRepository<CalCalendar, UUID> {

	List<CalCalendar> findByConnectionIdOrderByPrimaryDescNameAsc(UUID connectionId);

	List<CalCalendar> findByConnectionIdAndShownTrue(UUID connectionId);

	Optional<CalCalendar> findByIdAndOrganizationIdAndConnectionId(UUID id, UUID organizationId, UUID connectionId);

	Optional<CalCalendar> findByPushChannelId(String pushChannelId);

	@Query("select c.id from CalCalendar c where c.syncRequestedAt is not null order by c.syncRequestedAt")
	List<UUID> findSyncRequested();

	@Query("select c from CalCalendar c where c.pushChannelId is not null")
	List<CalCalendar> findWithPush();

	/* Targeted updates: they never overwrite sync fields saved at the same time by another transaction. */

	@Transactional
	@Modifying
	@Query("update CalCalendar c set c.syncRequestedAt = :at where c.id = :id and c.syncRequestedAt is null")
	int requestSync(@Param("id") UUID id, @Param("at") Instant at);

	@Transactional
	@Modifying
	@Query("update CalCalendar c set c.syncRequestedAt = null where c.id = :id and c.syncRequestedAt <= :upTo")
	int clearSyncRequest(@Param("id") UUID id, @Param("upTo") Instant upTo);

	@Transactional
	@Modifying
	@Query("""
			update CalCalendar c set c.pushChannelId = :channel, c.pushResourceId = :resource, c.pushTokenHash = :hash,
			c.pushExpiresAt = :expires, c.pushRetryAt = null, c.pushError = null where c.id = :id""")
	int savePush(@Param("id") UUID id, @Param("channel") String channelId, @Param("resource") String resourceId,
			@Param("hash") String tokenHash, @Param("expires") Instant expiresAt);

	@Transactional
	@Modifying
	@Query("""
			update CalCalendar c set c.pushChannelId = null, c.pushResourceId = null, c.pushTokenHash = null,
			c.pushExpiresAt = null where c.id = :id and c.pushChannelId = :channel""")
	int clearPush(@Param("id") UUID id, @Param("channel") String channelId);

	@Transactional
	@Modifying
	@Query("update CalCalendar c set c.pushRetryAt = :retry, c.pushError = :error where c.id = :id")
	int pushFailed(@Param("id") UUID id, @Param("retry") Instant retryAt, @Param("error") String error);
}
