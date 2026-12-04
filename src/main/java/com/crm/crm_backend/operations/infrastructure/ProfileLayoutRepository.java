package com.crm.crm_backend.operations.infrastructure;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.operations.domain.ProfileLayout;

public interface ProfileLayoutRepository extends JpaRepository<ProfileLayout, UUID> {

	Optional<ProfileLayout> findByOrganizationIdAndScope(UUID organizationId, String scope);
}
