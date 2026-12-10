package com.crm.crm_backend.projects.infrastructure;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.crm.crm_backend.projects.domain.PmComplianceItem;

public interface PmComplianceItemRepository extends JpaRepository<PmComplianceItem, UUID> {
	List<PmComplianceItem> findByOrganizationIdOrderByNextDueAsc(UUID organizationId);
	Optional<PmComplianceItem> findByIdAndOrganizationId(UUID id, UUID organizationId);

	@Query("select c from PmComplianceItem c where c.organizationId = :org and c.active = true "
			+ "and c.nextDue >= :from and c.nextDue <= :to order by c.nextDue asc")
	List<PmComplianceItem> findBetween(@Param("org") UUID org, @Param("from") LocalDate from, @Param("to") LocalDate to);

	@Query("select c from PmComplianceItem c where c.active = true and c.nextDue <= :until")
	List<PmComplianceItem> findDue(@Param("until") LocalDate until);
}
