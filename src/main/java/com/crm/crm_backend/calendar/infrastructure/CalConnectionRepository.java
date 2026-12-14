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

	Optional<CalConnection> findByOrganizationIdAndUserIdAndProvider(UUID organizationId, UUID userId, String provider);

	List<CalConnection> findByOrganizationIdAndProvider(UUID organizationId, String provider);

	/** All of one person's calendar accounts (Google and Microsoft). */
	List<CalConnection> findByOrganizationIdAndUserId(UUID organizationId, UUID userId);

	List<CalConnection> findByProviderAndStatus(String provider, String status);

	/** Connections of one outside account (Zoom user id), in every practice. */
	List<CalConnection> findByProviderAndAccountSubject(String provider, String accountSubject);

	/** Updates only these columns, so tokens refreshed in another transaction are never overwritten. */
	@Modifying
	@Query("update CalConnection c set c.timeZone = :tz, c.calendarsReadAt = :at, c.updatedAt = :at where c.id = :id")
	int markCalendarsRead(@Param("id") UUID id, @Param("tz") String timeZone, @Param("at") Instant at);
}
