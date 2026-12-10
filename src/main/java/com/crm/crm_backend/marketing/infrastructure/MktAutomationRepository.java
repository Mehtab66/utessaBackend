package com.crm.crm_backend.marketing.infrastructure;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.marketing.domain.MktAutomation;

public interface MktAutomationRepository extends JpaRepository<MktAutomation, UUID> {

	Optional<MktAutomation> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<MktAutomation> findByOrganizationIdOrderByCreatedAtAsc(UUID organizationId);

	List<MktAutomation> findByActiveTrue();
}
