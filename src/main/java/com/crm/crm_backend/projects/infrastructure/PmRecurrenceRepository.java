package com.crm.crm_backend.projects.infrastructure;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import com.crm.crm_backend.projects.domain.PmRecurrence;

public interface PmRecurrenceRepository extends JpaRepository<PmRecurrence, UUID> {
	List<PmRecurrence> findByProjectIdOrderByNextRunDateAsc(UUID projectId);
	Optional<PmRecurrence> findByIdAndOrganizationId(UUID id, UUID organizationId);
	@Query("select r from PmRecurrence r where r.active = true and r.nextRunDate <= :until")
	List<PmRecurrence> findDue(LocalDate until);
	@Query("select distinct r.organizationId from PmRecurrence r where r.active = true")
	List<UUID> organizationsWithActive();
}
