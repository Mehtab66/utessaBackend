package com.crm.crm_backend.crm.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.crm.domain.Referral;

public interface ReferralRepository extends JpaRepository<Referral, UUID> {

	List<Referral> findByOrganizationIdOrderByReceivedOnDescCreatedAtDesc(UUID organizationId);

	List<Referral> findByOrganizationIdAndPatientIdOrderByReceivedOnDesc(UUID organizationId, UUID patientId);

	Optional<Referral> findByIdAndOrganizationId(UUID id, UUID organizationId);

	/** Referrals created from any of these faxes (fax inbox shows what each fax became). */
	List<Referral> findByOrganizationIdAndSourceFaxIdIn(UUID organizationId, java.util.Collection<UUID> faxIds);
}
