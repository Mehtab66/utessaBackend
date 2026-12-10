package com.crm.crm_backend.projects.infrastructure;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmSettings;

public interface PmSettingsRepository extends JpaRepository<PmSettings, UUID> {
}
