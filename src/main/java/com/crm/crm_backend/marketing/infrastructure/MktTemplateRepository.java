package com.crm.crm_backend.marketing.infrastructure;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.marketing.domain.MktTemplate;

public interface MktTemplateRepository extends JpaRepository<MktTemplate, UUID> {

	Optional<MktTemplate> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<MktTemplate> findByOrganizationIdOrderByNameAsc(UUID organizationId);
}
