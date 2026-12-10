package com.crm.crm_backend.marketing.infrastructure;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.marketing.domain.MktCampaign;

public interface MktCampaignRepository extends JpaRepository<MktCampaign, UUID> {

	Optional<MktCampaign> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<MktCampaign> findByOrganizationIdOrderByCreatedAtDesc(UUID organizationId);

	List<MktCampaign> findByStatusAndScheduledAtBefore(String status, Instant when);

	long countByOrganizationIdAndAudienceId(UUID organizationId, UUID audienceId);
}
