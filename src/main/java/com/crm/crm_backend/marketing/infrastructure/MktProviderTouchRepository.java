package com.crm.crm_backend.marketing.infrastructure;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.marketing.domain.MktProviderTouch;

public interface MktProviderTouchRepository extends JpaRepository<MktProviderTouch, UUID> {

	Optional<MktProviderTouch> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<MktProviderTouch> findByOrganizationIdAndLeadIdOrderByCreatedAtDesc(UUID organizationId, UUID leadId);
}
