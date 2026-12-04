package com.crm.crm_backend.organization.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.organization.domain.RolePermissionSetting;

public interface RolePermissionSettingRepository extends JpaRepository<RolePermissionSetting, UUID> {

	List<RolePermissionSetting> findByOrganizationId(UUID organizationId);

	Optional<RolePermissionSetting> findByOrganizationIdAndRole(UUID organizationId, String role);
}
