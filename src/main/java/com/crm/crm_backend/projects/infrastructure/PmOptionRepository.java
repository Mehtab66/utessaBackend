package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmOption;

public interface PmOptionRepository extends JpaRepository<PmOption, UUID> {

	List<PmOption> findByOrganizationIdOrderByKindAscPositionAsc(UUID organizationId);

	List<PmOption> findByOrganizationIdAndKindOrderByPositionAsc(UUID organizationId, String kind);

	Optional<PmOption> findByIdAndOrganizationId(UUID id, UUID organizationId);
}
