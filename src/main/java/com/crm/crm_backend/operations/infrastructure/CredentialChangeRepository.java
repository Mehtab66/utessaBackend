package com.crm.crm_backend.operations.infrastructure;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.operations.domain.CredentialChange;

public interface CredentialChangeRepository extends JpaRepository<CredentialChange, UUID> {

	List<CredentialChange> findByOrganizationIdAndStaffIdOrderByCreatedAtDesc(UUID organizationId, UUID staffId);
}
