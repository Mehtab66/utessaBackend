package com.crm.crm_backend.timeclock.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.timeclock.domain.Blackout;

public interface BlackoutRepository extends JpaRepository<Blackout, UUID> {

	List<Blackout> findByOrganizationIdOrderByStartDateAsc(UUID organizationId);

	Optional<Blackout> findByIdAndOrganizationId(UUID id, UUID organizationId);
}
