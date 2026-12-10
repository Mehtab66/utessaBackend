package com.crm.crm_backend.projects.infrastructure;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.crm.crm_backend.projects.domain.PmMilestone;

public interface PmMilestoneRepository extends JpaRepository<PmMilestone, UUID> {

	List<PmMilestone> findByProjectIdOrderByPositionAsc(UUID projectId);

	List<PmMilestone> findByProjectIdIn(Collection<UUID> projectIds);

	Optional<PmMilestone> findByIdAndOrganizationId(UUID id, UUID organizationId);

	@Query("select coalesce(max(m.position), -1) from PmMilestone m where m.projectId = :project")
	int maxPosition(@Param("project") UUID project);
}
