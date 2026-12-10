package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.crm.crm_backend.projects.domain.PmHandover;

public interface PmHandoverRepository extends JpaRepository<PmHandover, UUID> {
	Optional<PmHandover> findByIdAndOrganizationId(UUID id, UUID organizationId);

	@Query("select h from PmHandover h where h.organizationId = :org and h.acknowledgedAt is null "
			+ "and (h.toUserId = :user or h.fromUserId = :user) order by h.createdAt desc")
	List<PmHandover> findPendingForUser(@Param("org") UUID org, @Param("user") UUID user);

	List<PmHandover> findTop30ByOrganizationIdOrderByCreatedAtDesc(UUID organizationId);
}
