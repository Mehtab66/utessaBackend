package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmImportJob;

public interface PmImportJobRepository extends JpaRepository<PmImportJob, UUID> {
	List<PmImportJob> findByOrganizationIdOrderByCreatedAtDesc(UUID organizationId);

	Optional<PmImportJob> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<PmImportJob> findByStatusOrderByCreatedAtAsc(String status);
}
