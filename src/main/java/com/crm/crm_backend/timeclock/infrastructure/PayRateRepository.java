package com.crm.crm_backend.timeclock.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.timeclock.domain.PayRate;

public interface PayRateRepository extends JpaRepository<PayRate, UUID> {

	Optional<PayRate> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<PayRate> findByOrganizationIdOrderByEffectiveFromAsc(UUID organizationId);

	Optional<PayRate> findByOrganizationIdAndUserIdAndEffectiveFrom(UUID organizationId, UUID userId, java.time.LocalDate effectiveFrom);
}
