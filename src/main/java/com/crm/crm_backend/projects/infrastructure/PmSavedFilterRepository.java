package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.crm.crm_backend.projects.domain.PmSavedFilter;

public interface PmSavedFilterRepository extends JpaRepository<PmSavedFilter, UUID> {
	@Query("select f from PmSavedFilter f where f.organizationId = :org and (f.userId = :user or f.shared = true) order by f.name asc")
	List<PmSavedFilter> findVisible(@Param("org") UUID org, @Param("user") UUID user);
	Optional<PmSavedFilter> findByIdAndOrganizationId(UUID id, UUID organizationId);
}
