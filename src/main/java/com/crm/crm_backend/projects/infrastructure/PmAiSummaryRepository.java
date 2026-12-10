package com.crm.crm_backend.projects.infrastructure;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmAiSummary;

public interface PmAiSummaryRepository extends JpaRepository<PmAiSummary, UUID> {
	Optional<PmAiSummary> findByEntityTypeAndEntityIdAndKind(String entityType, UUID entityId, String kind);
}
