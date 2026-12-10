package com.crm.crm_backend.projects.infrastructure;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.crm.crm_backend.projects.domain.PmProject;

/** Projects. JPQL queries never see projects in the trash; the native trash queries below do. */
public interface PmProjectRepository extends JpaRepository<PmProject, UUID> {

	List<PmProject> findByOrganizationIdOrderByCreatedAtDesc(UUID organizationId);

	Optional<PmProject> findByIdAndOrganizationId(UUID id, UUID organizationId);

	@Query("select distinct p.organizationId from PmProject p")
	List<UUID> findDistinctOrganizationIds();

	@Query(value = "select * from pm_projects where organization_id = :org and deleted_at is not null order by deleted_at desc",
			nativeQuery = true)
	List<PmProject> findTrashed(@Param("org") UUID org);

	@Query(value = "select * from pm_projects where id = :id and organization_id = :org and deleted_at is not null", nativeQuery = true)
	Optional<PmProject> findTrashedById(@Param("id") UUID id, @Param("org") UUID org);

	@Query(value = "select * from pm_projects where id in (:ids)", nativeQuery = true)
	List<PmProject> findAnyByIds(@Param("ids") List<UUID> ids);

	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query(value = "update pm_projects set deleted_at = null, deleted_by_user_id = null where id = :id", nativeQuery = true)
	int restore(@Param("id") UUID id);

	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query(value = "delete from pm_projects where id = :id and deleted_at is not null", nativeQuery = true)
	int purge(@Param("id") UUID id);

	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query(value = "delete from pm_projects where deleted_at < :cutoff", nativeQuery = true)
	int purgeOlderThan(@Param("cutoff") Instant cutoff);
}
