package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.crm.crm_backend.projects.domain.PmStatus;

public interface PmStatusRepository extends JpaRepository<PmStatus, UUID> {

	/** Practice-wide defaults (project_id is null). */
	@Query("select s from PmStatus s where s.organizationId = :org and s.projectId is null order by s.position asc")
	List<PmStatus> findPracticeDefaults(@Param("org") UUID org);

	@Query("select s from PmStatus s where s.organizationId = :org and s.projectId = :project order by s.position asc")
	List<PmStatus> findByProject(@Param("org") UUID org, @Param("project") UUID project);

	Optional<PmStatus> findByIdAndOrganizationId(UUID id, UUID organizationId);

	/** Legacy helper used before per-project statuses — prefer findPracticeDefaults. */
	default List<PmStatus> findByOrganizationIdOrderByPositionAsc(UUID organizationId) {
		return findPracticeDefaults(organizationId);
	}
}
