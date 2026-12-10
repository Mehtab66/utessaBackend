package com.crm.crm_backend.marketing.infrastructure;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.marketing.domain.MktSocialPost;

public interface MktSocialPostRepository extends JpaRepository<MktSocialPost, UUID> {

	Optional<MktSocialPost> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<MktSocialPost> findByOrganizationIdOrderByScheduledForAscCreatedAtDesc(UUID organizationId);
}
