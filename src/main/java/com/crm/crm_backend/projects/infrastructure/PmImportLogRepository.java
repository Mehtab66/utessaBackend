package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmImportLog;

public interface PmImportLogRepository extends JpaRepository<PmImportLog, UUID> {
	List<PmImportLog> findByJobIdOrderByRowNumberAscCreatedAtAsc(UUID jobId);

	void deleteByJobId(UUID jobId);
}
