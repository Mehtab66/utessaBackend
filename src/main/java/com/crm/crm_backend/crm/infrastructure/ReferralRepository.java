package com.crm.crm_backend.crm.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.crm.crm_backend.crm.domain.Referral;

import jakarta.persistence.LockModeType;

public interface ReferralRepository extends JpaRepository<Referral, UUID> {

	List<Referral> findByOrganizationIdOrderByReceivedOnDescCreatedAtDesc(UUID organizationId);

	List<Referral> findByOrganizationIdAndPatientIdOrderByReceivedOnDesc(UUID organizationId, UUID patientId);

	List<Referral> findByOrganizationIdAndDirectionAndPatientIdInOrderByCreatedAtDesc(UUID organizationId, String direction, java.util.Collection<UUID> patientIds);

	Optional<Referral> findByIdAndOrganizationId(UUID id, UUID organizationId);

	/** Same, locked until the transaction ends, so two clicks can't take the same step twice. */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select r from Referral r where r.id = :id and r.organizationId = :org")
	Optional<Referral> lock(@Param("id") UUID id, @Param("org") UUID org);

	List<Referral> findByDueOnBefore(java.time.LocalDate day);

	/** Referrals created from any of these faxes (fax inbox shows what each fax became). */
	List<Referral> findByOrganizationIdAndSourceFaxIdIn(UUID organizationId, java.util.Collection<UUID> faxIds);
}
