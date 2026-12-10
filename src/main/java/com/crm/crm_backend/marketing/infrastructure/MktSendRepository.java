package com.crm.crm_backend.marketing.infrastructure;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.marketing.domain.MktSend;

public interface MktSendRepository extends JpaRepository<MktSend, UUID> {

	Optional<MktSend> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<MktSend> findByOrganizationIdAndSourceTypeAndSourceIdOrderByCreatedAtAsc(UUID organizationId, String sourceType, UUID sourceId);

	List<MktSend> findByOrganizationIdAndPatientIdOrderByCreatedAtDesc(UUID organizationId, UUID patientId);

	Optional<MktSend> findByToken(String token);

	List<MktSend> findTop500ByStatusAndSendAfterBeforeOrderBySendAfterAsc(String status, Instant when);

	List<MktSend> findByOrganizationIdAndCreatedAtAfter(UUID organizationId, Instant after);
}
