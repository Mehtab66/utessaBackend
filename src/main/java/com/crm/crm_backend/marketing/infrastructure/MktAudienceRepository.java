package com.crm.crm_backend.marketing.infrastructure;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.marketing.domain.MktAudience;

public interface MktAudienceRepository extends JpaRepository<MktAudience, UUID> {

	Optional<MktAudience> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<MktAudience> findByOrganizationIdOrderByNameAsc(UUID organizationId);
}
