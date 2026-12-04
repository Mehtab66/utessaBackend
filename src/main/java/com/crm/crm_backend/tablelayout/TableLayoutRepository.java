package com.crm.crm_backend.tablelayout;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface TableLayoutRepository extends JpaRepository<TableLayout, UUID> {

	Optional<TableLayout> findByOrganizationIdAndTableKey(UUID organizationId, String tableKey);

	/** Platform-wide tables (super admin pages) have no practice. */
	Optional<TableLayout> findByOrganizationIdIsNullAndTableKey(String tableKey);
}
