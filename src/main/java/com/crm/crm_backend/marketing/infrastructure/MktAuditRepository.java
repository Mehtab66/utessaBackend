package com.crm.crm_backend.marketing.infrastructure;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.marketing.domain.MktAudit;

public interface MktAuditRepository extends JpaRepository<MktAudit, UUID> {

	Optional<MktAudit> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<MktAudit> findTop500ByOrganizationIdOrderByCreatedAtDesc(UUID organizationId);

	List<MktAudit> findByOrganizationIdAndPatientIdOrderByCreatedAtDesc(UUID organizationId, UUID patientId);
}
