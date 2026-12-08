package com.crm.crm_backend.timeclock.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.timeclock.domain.TcAlert;

public interface TcAlertRepository extends JpaRepository<TcAlert, UUID> {

	Optional<TcAlert> findByIdAndOrganizationIdAndUserId(UUID id, UUID organizationId, UUID userId);

	List<TcAlert> findTop50ByOrganizationIdAndUserIdOrderByCreatedAtDesc(UUID organizationId, UUID userId);

	List<TcAlert> findByOrganizationIdAndUserIdAndReadAtIsNull(UUID organizationId, UUID userId);

	long countByOrganizationIdAndUserIdAndReadAtIsNull(UUID organizationId, UUID userId);

	boolean existsByOrganizationIdAndUserIdAndRefKey(UUID organizationId, UUID userId, String refKey);
}
