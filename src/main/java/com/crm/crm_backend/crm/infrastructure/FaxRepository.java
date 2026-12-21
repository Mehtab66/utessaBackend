package com.crm.crm_backend.crm.infrastructure;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.crm.crm_backend.crm.domain.Fax;
import com.crm.crm_backend.crm.domain.PhoneConfig;
import com.crm.crm_backend.crm.domain.PhoneMessage;
import com.crm.crm_backend.crm.domain.Voicemail;

import jakarta.persistence.LockModeType;

public interface FaxRepository extends JpaRepository<Fax, UUID> {
	List<FaxSummary> findByOrganizationIdOrderByCreatedAtDesc(UUID organizationId);

	Optional<Fax> findByIdAndOrganizationId(UUID id, UUID organizationId);

	/** Same, locked until the transaction ends, so two people can't sort the same fax at once. */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select f from Fax f where f.id = :id and f.organizationId = :org")
	Optional<Fax> lock(@Param("id") UUID id, @Param("org") UUID org);

	List<Fax> findByOrganizationIdAndSplitFromId(UUID organizationId, UUID splitFromId);

	boolean existsByOrganizationIdAndDirectionAndExternalId(UUID organizationId, String direction, String externalId);

	boolean existsByOrganizationIdAndDirectionAndFileHashAndStatusNot(UUID organizationId, String direction, String fileHash, String status);

	long countByOrganizationIdAndDirectionAndStatus(UUID organizationId, String direction, String status);

	java.util.Optional<Fax> findFirstByReferralIdAndPurposeOrderByCreatedAtDesc(UUID referralId, String purpose);
}
