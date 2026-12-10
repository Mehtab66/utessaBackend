package com.crm.crm_backend.projects.infrastructure;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmCheck;

public interface PmCheckRepository extends JpaRepository<PmCheck, UUID> {

	List<PmCheck> findByTaskIdOrderByPositionAsc(UUID taskId);

	List<PmCheck> findByTaskIdIn(Collection<UUID> taskIds);

	Optional<PmCheck> findByIdAndOrganizationId(UUID id, UUID organizationId);
}
