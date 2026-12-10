package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmTaskDep;

public interface PmTaskDepRepository extends JpaRepository<PmTaskDep, UUID> {
	List<PmTaskDep> findByProjectId(UUID projectId);
	Optional<PmTaskDep> findByIdAndOrganizationId(UUID id, UUID organizationId);
	boolean existsByPredecessorIdAndSuccessorId(UUID predecessorId, UUID successorId);
	void deleteByPredecessorIdOrSuccessorId(UUID predecessorId, UUID successorId);
}
