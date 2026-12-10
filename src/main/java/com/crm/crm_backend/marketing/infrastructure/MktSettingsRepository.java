package com.crm.crm_backend.marketing.infrastructure;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.marketing.domain.MktSettings;

public interface MktSettingsRepository extends JpaRepository<MktSettings, UUID> {
}
