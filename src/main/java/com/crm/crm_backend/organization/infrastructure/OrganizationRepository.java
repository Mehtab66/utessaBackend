package com.crm.crm_backend.organization.infrastructure;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.organization.domain.Organization;

public interface OrganizationRepository extends JpaRepository<Organization, UUID> {
	boolean existsBySlug(String slug);
	Optional<Organization> findBySlug(String slug);

	/** Starts the free trial of a free account. Returns 0 when the practice already had one, so it can only happen once. */
	@Transactional
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("update Organization o set o.trialStartsAt = :start, o.trialEndsAt = :end "
			+ "where o.id = :id and o.referralsFree = true and o.trialEndsAt <= o.trialStartsAt")
	int startFirstTrial(UUID id, Instant start, Instant end);
}
