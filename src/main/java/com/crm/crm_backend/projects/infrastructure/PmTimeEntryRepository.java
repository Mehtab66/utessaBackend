package com.crm.crm_backend.projects.infrastructure;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.crm.crm_backend.projects.domain.PmTimeEntry;

public interface PmTimeEntryRepository extends JpaRepository<PmTimeEntry, UUID> {
	List<PmTimeEntry> findByTaskIdOrderByWorkDateDesc(UUID taskId);
	Optional<PmTimeEntry> findByIdAndOrganizationId(UUID id, UUID organizationId);
	List<PmTimeEntry> findByOrganizationIdAndWorkDateBetween(UUID organizationId, LocalDate from, LocalDate to);
	List<PmTimeEntry> findByProjectIdAndWorkDateBetween(UUID projectId, LocalDate from, LocalDate to);

	@Query("select coalesce(sum(e.minutes), 0) from PmTimeEntry e where e.taskId = :task")
	int sumMinutesByTask(@Param("task") UUID task);

	@Query("select e.taskId, coalesce(sum(e.minutes), 0) from PmTimeEntry e where e.taskId in :ids group by e.taskId")
	List<Object[]> sumMinutesByTaskIds(@Param("ids") Collection<UUID> ids);

	@Query("select e.userId, coalesce(sum(e.minutes), 0) from PmTimeEntry e where e.organizationId = :org and e.workDate between :from and :to group by e.userId")
	List<Object[]> sumByUser(@Param("org") UUID org, @Param("from") LocalDate from, @Param("to") LocalDate to);
}
