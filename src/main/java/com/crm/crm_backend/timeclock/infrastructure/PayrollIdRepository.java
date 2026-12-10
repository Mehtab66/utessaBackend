package com.crm.crm_backend.timeclock.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.timeclock.domain.PayrollId;

public interface PayrollIdRepository extends JpaRepository<PayrollId, UUID> {

	List<PayrollId> findByOrganizationId(UUID organizationId);

	Optional<PayrollId> findByOrganizationIdAndUserId(UUID organizationId, UUID userId);
}
