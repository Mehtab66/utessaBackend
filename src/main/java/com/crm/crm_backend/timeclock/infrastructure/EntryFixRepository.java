package com.crm.crm_backend.timeclock.infrastructure;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.timeclock.domain.EntryFix;

public interface EntryFixRepository extends JpaRepository<EntryFix, UUID> {

	Optional<EntryFix> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<EntryFix> findByOrganizationIdAndStatusOrderByCreatedAtAsc(UUID organizationId, String status);

	List<EntryFix> findByOrganizationIdAndUserIdAndCreatedAtGreaterThanOrderByCreatedAtDesc(UUID organizationId, UUID userId, Instant after);

	List<EntryFix> findByOrganizationIdAndStatusInAndClockInGreaterThanEqualAndClockInLessThan(UUID organizationId,
			Collection<String> statuses, Instant from, Instant to);

	boolean existsByOrganizationIdAndEntryIdAndStatus(UUID organizationId, UUID entryId, String status);
}
