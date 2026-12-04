package com.crm.crm_backend.organization.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.organization.domain.PracticeRole;

public interface PracticeRoleRepository extends JpaRepository<PracticeRole, UUID> {

	List<PracticeRole> findByOrganizationId(UUID organizationId);

	Optional<PracticeRole> findByIdAndOrganizationId(UUID id, UUID organizationId);
}
