package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmStatus;

public interface PmStatusRepository extends JpaRepository<PmStatus, UUID> {

	List<PmStatus> findByOrganizationIdOrderByPositionAsc(UUID organizationId);
}
