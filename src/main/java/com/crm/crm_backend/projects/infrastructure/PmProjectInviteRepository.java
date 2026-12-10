package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmProjectInvite;

public interface PmProjectInviteRepository extends JpaRepository<PmProjectInvite, UUID> {

	List<PmProjectInvite> findByProjectIdOrderByCreatedAtAsc(UUID projectId);

	List<PmProjectInvite> findByOrganizationIdAndEmailIgnoreCase(UUID organizationId, String email);

	Optional<PmProjectInvite> findByProjectIdAndEmailIgnoreCase(UUID projectId, String email);

	Optional<PmProjectInvite> findByIdAndProjectId(UUID id, UUID projectId);
}
