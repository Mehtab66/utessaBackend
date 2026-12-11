package com.crm.crm_backend.calendar.infrastructure;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.calendar.domain.CalAuditEntry;

public interface CalAuditRepository extends JpaRepository<CalAuditEntry, UUID> {

	List<CalAuditEntry> findTop50ByOrganizationIdOrderByCreatedAtDesc(UUID organizationId);
}
