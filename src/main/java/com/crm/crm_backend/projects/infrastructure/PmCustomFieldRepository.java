package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmCustomField;

public interface PmCustomFieldRepository extends JpaRepository<PmCustomField, UUID> {
	List<PmCustomField> findByOrganizationIdOrderByPositionAsc(UUID organizationId);
	List<PmCustomField> findByOrganizationIdAndAppliesToAndActiveTrueOrderByPositionAsc(UUID organizationId, String appliesTo);
	Optional<PmCustomField> findByIdAndOrganizationId(UUID id, UUID organizationId);
	boolean existsByOrganizationIdAndFieldKeyIgnoreCase(UUID organizationId, String fieldKey);
}
