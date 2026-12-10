package com.crm.crm_backend.timeclock.infrastructure;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.timeclock.domain.PayPeriod;

public interface PayPeriodRepository extends JpaRepository<PayPeriod, UUID> {

	Optional<PayPeriod> findByOrganizationIdAndPeriodStart(UUID organizationId, LocalDate periodStart);

	boolean existsByOrganizationIdAndPeriodStartLessThanEqualAndPeriodEndGreaterThanEqual(UUID organizationId, LocalDate day, LocalDate day2);

	List<PayPeriod> findTop12ByOrganizationIdOrderByPeriodStartDesc(UUID organizationId);
}
