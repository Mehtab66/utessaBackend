package com.crm.crm_backend.team.infrastructure;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.team.domain.AccessAuditEntry;

public interface AccessAuditRepository extends JpaRepository<AccessAuditEntry, UUID> {

	List<AccessAuditEntry> findTop200ByOrganizationIdOrderByCreatedAtDesc(UUID organizationId);
}
