package com.crm.crm_backend.calendar.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import java.time.Instant;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.crm.crm_backend.calendar.domain.CalConnection;

public interface CalConnectionRepository extends JpaRepository<CalConnection, UUID> {

	// Every lookup below reads people's own accounts only (purpose USER). Shared team mailboxes (purpose TEAM)
	// are reached only through the team queries at the end, so calendar code never sees them.

	@Query("select c from CalConnection c where c.organizationId = :org and c.userId = :user and c.provider = :provider and c.purpose = 'USER'")
	Optional<CalConnection> findByOrganizationIdAndUserIdAndProvider(@Param("org") UUID organizationId, @Param("user") UUID userId,
			@Param("provider") String provider);

	@Query("select c from CalConnection c where c.organizationId = :org and c.provider = :provider and c.purpose = 'USER'")
	List<CalConnection> findByOrganizationIdAndProvider(@Param("org") UUID organizationId, @Param("provider") String provider);

	/** All of one person's calendar accounts (Google and Microsoft). */
	@Query("select c from CalConnection c where c.organizationId = :org and c.userId = :user and c.purpose = 'USER'")
	List<CalConnection> findByOrganizationIdAndUserId(@Param("org") UUID organizationId, @Param("user") UUID userId);

	@Query("select c from CalConnection c where c.provider = :provider and c.status = :status and c.purpose = 'USER'")
	List<CalConnection> findByProviderAndStatus(@Param("provider") String provider, @Param("status") String status);

	/** Connections of one outside account (Zoom user id), in every practice. */
	@Query("select c from CalConnection c where c.provider = :provider and c.accountSubject = :subject and c.purpose = 'USER'")
	List<CalConnection> findByProviderAndAccountSubject(@Param("provider") String provider, @Param("subject") String accountSubject);

	/** A practice's team mailbox sign-ins. */
	@Query("select c from CalConnection c where c.organizationId = :org and c.purpose = 'TEAM' order by c.connectedAt")
	List<CalConnection> findTeam(@Param("org") UUID organizationId);

	/** Team mailbox sign-ins in every practice with this status (mail sync). */
	@Query("select c from CalConnection c where c.status = :status and c.purpose = 'TEAM'")
	List<CalConnection> findTeamByStatus(@Param("status") String status);

	/** Any connection (own or team) of one account in a practice. */
	@Query("select c from CalConnection c where c.organizationId = :org and c.provider = :provider and c.accountSubject = :subject")
	List<CalConnection> findAnyByAccount(@Param("org") UUID organizationId, @Param("provider") String provider,
			@Param("subject") String accountSubject);

	/** Updates only these columns, so tokens refreshed in another transaction are never overwritten. */
	@Modifying
	@Query("update CalConnection c set c.timeZone = :tz, c.calendarsReadAt = :at, c.updatedAt = :at where c.id = :id")
	int markCalendarsRead(@Param("id") UUID id, @Param("tz") String timeZone, @Param("at") Instant at);
}
