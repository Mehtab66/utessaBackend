package com.crm.crm_backend.marketing.infrastructure;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.marketing.domain.MktReviewRequest;

public interface MktReviewRequestRepository extends JpaRepository<MktReviewRequest, UUID> {

	Optional<MktReviewRequest> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<MktReviewRequest> findByOrganizationIdOrderByCreatedAtDesc(UUID organizationId);

	Optional<MktReviewRequest> findByToken(String token);

	List<MktReviewRequest> findByOrganizationIdAndPatientIdAndCreatedAtAfter(UUID organizationId, UUID patientId, Instant after);
}
