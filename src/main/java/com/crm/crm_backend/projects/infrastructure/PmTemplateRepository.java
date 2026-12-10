package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmTemplate;

public interface PmTemplateRepository extends JpaRepository<PmTemplate, UUID> {

	List<PmTemplate> findByOrganizationIdOrderByNameAsc(UUID organizationId);

	Optional<PmTemplate> findByIdAndOrganizationId(UUID id, UUID organizationId);
}
