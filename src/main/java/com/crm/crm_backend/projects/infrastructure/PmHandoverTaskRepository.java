package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmHandoverTask;

public interface PmHandoverTaskRepository extends JpaRepository<PmHandoverTask, UUID> {
	List<PmHandoverTask> findByHandoverId(UUID handoverId);
	List<PmHandoverTask> findByHandoverIdIn(java.util.Collection<UUID> handoverIds);
}
