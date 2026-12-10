package com.crm.crm_backend.timeclock.infrastructure;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.timeclock.domain.BalanceEntry;

public interface BalanceEntryRepository extends JpaRepository<BalanceEntry, UUID> {

	List<BalanceEntry> findByOrganizationIdAndUserIdOrderByCreatedAtDesc(UUID organizationId, UUID userId);

	List<BalanceEntry> findByOrganizationId(UUID organizationId);

	List<BalanceEntry> findByOrganizationIdAndTimesheetId(UUID organizationId, UUID timesheetId);

	boolean existsByOrganizationIdAndUserIdAndRefKey(UUID organizationId, UUID userId, String refKey);
}
