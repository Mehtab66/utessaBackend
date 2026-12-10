package com.crm.crm_backend.marketing.infrastructure;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.crm.crm_backend.marketing.domain.MktConsent;

public interface MktConsentRepository extends JpaRepository<MktConsent, UUID> {

	List<MktConsent> findByOrganizationIdAndPatientIdOrderByCreatedAtDesc(UUID organizationId, UUID patientId);

	/** Newest row per patient, channel and purpose for these patients. */
	@Query("""
			select c from MktConsent c where c.organizationId = :org and c.patientId in :ids
			and c.createdAt = (select max(c2.createdAt) from MktConsent c2 where c2.organizationId = c.organizationId
			  and c2.patientId = c.patientId and c2.channel = c.channel and c2.purpose = c.purpose)
			""")
	List<MktConsent> latestFor(@Param("org") UUID org, @Param("ids") Collection<UUID> ids);

	@Query("""
			select c from MktConsent c where c.organizationId = :org
			and c.createdAt = (select max(c2.createdAt) from MktConsent c2 where c2.organizationId = c.organizationId
			  and c2.patientId = c.patientId and c2.channel = c.channel and c2.purpose = c.purpose)
			""")
	List<MktConsent> latestAll(@Param("org") UUID org);
}
