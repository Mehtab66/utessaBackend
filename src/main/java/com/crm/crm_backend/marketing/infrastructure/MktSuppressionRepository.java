package com.crm.crm_backend.marketing.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.marketing.domain.MktSuppression;

public interface MktSuppressionRepository extends JpaRepository<MktSuppression, UUID> {

	Optional<MktSuppression> findByOrganizationIdAndChannelAndContact(UUID organizationId, String channel, String contact);

	List<MktSuppression> findByOrganizationIdOrderByCreatedAtDesc(UUID organizationId);

	List<MktSuppression> findByOrganizationId(UUID organizationId);

	Optional<MktSuppression> findByIdAndOrganizationId(UUID id, UUID organizationId);
}
