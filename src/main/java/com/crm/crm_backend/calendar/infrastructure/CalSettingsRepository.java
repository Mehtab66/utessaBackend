package com.crm.crm_backend.calendar.infrastructure;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.calendar.domain.CalSettings;

public interface CalSettingsRepository extends JpaRepository<CalSettings, UUID> {

	Optional<CalSettings> findByOrganizationId(UUID organizationId);
}
