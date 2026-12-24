package com.crm.crm_backend.projects.infrastructure;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.crm.crm_backend.projects.domain.PmTask;

/** Tasks. JPQL queries never see tasks in the trash; the native trash queries below do. */
public interface PmTaskRepository extends JpaRepository<PmTask, UUID> {

	Optional<PmTask> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<PmTask> findByOrganizationId(UUID organizationId);

	List<PmTask> findByProjectIdOrderByPositionAsc(UUID projectId);

	List<PmTask> findByProjectIdAndStatusIdAndParentIdIsNullOrderByPositionAsc(UUID projectId, UUID statusId);

	List<PmTask> findByParentIdOrderByPositionAsc(UUID parentId);

	List<PmTask> findByParentIdIn(Collection<UUID> parentIds);

	List<PmTask> findByOrganizationIdAndDueDateBetween(UUID organizationId, LocalDate from, LocalDate to);

	List<PmTask> findByStatusIdIn(Collection<UUID> statusIds);

	List<PmTask> findByMilestoneId(UUID milestoneId);

	/** Tasks given to this person. */
	@Query("select t from PmTask t where t.organizationId = :org and exists (select 1 from PmTaskPerson x "
			+ "where x.taskId = t.id and x.userId = :user and x.kind = 'ASSIGNEE')")
	List<PmTask> findAssigned(@Param("org") UUID org, @Param("user") UUID user);

	/** Open tasks due on or before a day (for reminders). */
	@Query("select t from PmTask t where t.organizationId = :org and t.completedAt is null "
			+ "and t.dueDate is not null and t.dueDate <= :until")
	List<PmTask> findOpenDueBy(@Param("org") UUID org, @Param("until") LocalDate until);

	@Query("select distinct t.organizationId from PmTask t where t.completedAt is null and t.dueDate is not null")
	List<UUID> organizationsWithOpenDueTasks();

	List<PmTask> findByQueueId(UUID queueId);

	@Query("select t from PmTask t where t.organizationId = :org and t.completedAt is null and t.queueId is not null")
	List<PmTask> findOpenInQueues(@Param("org") UUID org);

	@Query("select t from PmTask t where t.completedAt is null and t.slaDueAt is not null and t.slaBreachedAt is null")
	List<PmTask> findOpenWithSla();

	Optional<PmTask> findByOrganizationIdAndSourceKey(UUID organizationId, String sourceKey);

	/** Also true for a task in the trash, so a task somebody deleted is not made again. */
	@Query(value = "select exists (select 1 from pm_tasks where organization_id = :org and source_key = :key)", nativeQuery = true)
	boolean madeBefore(@Param("org") UUID org, @Param("key") String key);

	@Query("select t from PmTask t where t.recurrenceId = :recurrence and t.completedAt is null")
	List<PmTask> findOpenByRecurrence(@Param("recurrence") UUID recurrence);

	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query("update PmTask t set t.slaPolicyId = null, t.slaDueAt = null, t.slaBreachedAt = null, t.escalatedAt = null where t.slaPolicyId = :policy")
	int clearSlaPolicy(@Param("policy") UUID policy);

	@Query("select coalesce(max(t.position), -1) from PmTask t where t.projectId = :project and t.statusId = :status and t.parentId is null")
	int maxPosition(@Param("project") UUID project, @Param("status") UUID status);

	@Query("select coalesce(max(t.position), -1) from PmTask t where t.parentId = :parent")
	int maxChildPosition(@Param("parent") UUID parent);

	/** Moves every task (trashed ones too) out of a status that is being removed. */
	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query(value = "update pm_tasks set status_id = :to where status_id = :from", nativeQuery = true)
	int moveStatus(@Param("from") UUID from, @Param("to") UUID to);

	/* ── Trash ──────────────────────────────────────────────────────── */

	@Query(value = "select * from pm_tasks where organization_id = :org and deleted_at is not null and deleted_with_parent = false "
			+ "order by deleted_at desc", nativeQuery = true)
	List<PmTask> findTrashed(@Param("org") UUID org);

	@Query(value = "select * from pm_tasks where id = :id and organization_id = :org and deleted_at is not null", nativeQuery = true)
	Optional<PmTask> findTrashedById(@Param("id") UUID id, @Param("org") UUID org);

	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query(value = "update pm_tasks set deleted_at = :at, deleted_by_user_id = :by, deleted_with_parent = true "
			+ "where parent_id = :parent and deleted_at is null", nativeQuery = true)
	int trashChildren(@Param("parent") UUID parent, @Param("at") Instant at, @Param("by") UUID by);

	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query(value = "update pm_tasks set deleted_at = :at, deleted_by_user_id = :by, deleted_with_parent = true "
			+ "where project_id = :project and deleted_at is null", nativeQuery = true)
	int trashProjectTasks(@Param("project") UUID project, @Param("at") Instant at, @Param("by") UUID by);

	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query(value = "update pm_tasks set deleted_at = null, deleted_by_user_id = null, deleted_with_parent = false "
			+ "where id = :id or (parent_id = :id and deleted_with_parent = true)", nativeQuery = true)
	int restoreWithChildren(@Param("id") UUID id);

	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query(value = "update pm_tasks set deleted_at = null, deleted_by_user_id = null, deleted_with_parent = false "
			+ "where project_id = :project and deleted_with_parent = true", nativeQuery = true)
	int restoreProjectTasks(@Param("project") UUID project);

	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query(value = "delete from pm_tasks where id = :id and deleted_at is not null", nativeQuery = true)
	int purge(@Param("id") UUID id);

	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query(value = "delete from pm_tasks where deleted_at < :cutoff and deleted_with_parent = false", nativeQuery = true)
	int purgeOlderThan(@Param("cutoff") Instant cutoff);
}
