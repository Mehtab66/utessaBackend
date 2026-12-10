package com.crm.crm_backend.marketing.infrastructure;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.marketing.domain.MktKeywordEvent;

public interface MktKeywordEventRepository extends JpaRepository<MktKeywordEvent, UUID> {

	Optional<MktKeywordEvent> findByIdAndOrganizationId(UUID id, UUID organizationId);

	boolean existsByMessageId(UUID messageId);

	List<MktKeywordEvent> findTop100ByOrganizationIdAndActionNotOrderByCreatedAtDesc(UUID organizationId, String action);
}
