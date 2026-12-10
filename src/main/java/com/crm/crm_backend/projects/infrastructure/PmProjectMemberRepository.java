package com.crm.crm_backend.projects.infrastructure;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmProjectMember;

public interface PmProjectMemberRepository extends JpaRepository<PmProjectMember, UUID> {

	List<PmProjectMember> findByProjectId(UUID projectId);

	List<PmProjectMember> findByProjectIdIn(Collection<UUID> projectIds);

	List<PmProjectMember> findByOrganizationIdAndUserId(UUID organizationId, UUID userId);

	Optional<PmProjectMember> findByProjectIdAndUserId(UUID projectId, UUID userId);
}
