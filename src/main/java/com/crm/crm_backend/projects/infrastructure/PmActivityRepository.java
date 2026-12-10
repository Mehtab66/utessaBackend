package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmActivity;

public interface PmActivityRepository extends JpaRepository<PmActivity, UUID> {

	List<PmActivity> findTop50ByTaskIdOrderByCreatedAtDesc(UUID taskId);

	List<PmActivity> findTop30ByProjectIdOrderByCreatedAtDesc(UUID projectId);
}
