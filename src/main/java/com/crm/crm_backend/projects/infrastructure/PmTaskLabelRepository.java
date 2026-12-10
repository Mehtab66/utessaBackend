package com.crm.crm_backend.projects.infrastructure;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmTaskLabel;

public interface PmTaskLabelRepository extends JpaRepository<PmTaskLabel, UUID> {

	List<PmTaskLabel> findByTaskId(UUID taskId);

	List<PmTaskLabel> findByTaskIdIn(Collection<UUID> taskIds);
}
