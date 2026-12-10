package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmAlert;

public interface PmAlertRepository extends JpaRepository<PmAlert, UUID> {

	Optional<PmAlert> findByIdAndOrganizationIdAndUserId(UUID id, UUID organizationId, UUID userId);

	List<PmAlert> findTop50ByOrganizationIdAndUserIdOrderByCreatedAtDesc(UUID organizationId, UUID userId);

	List<PmAlert> findByOrganizationIdAndUserIdAndReadAtIsNull(UUID organizationId, UUID userId);

	long countByOrganizationIdAndUserIdAndReadAtIsNull(UUID organizationId, UUID userId);

	boolean existsByOrganizationIdAndUserIdAndRefKey(UUID organizationId, UUID userId, String refKey);
}
