package com.crm.crm_backend.marketing.infrastructure;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.marketing.domain.MktProviderLead;

public interface MktProviderLeadRepository extends JpaRepository<MktProviderLead, UUID> {

	Optional<MktProviderLead> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<MktProviderLead> findByOrganizationIdOrderByUpdatedAtDesc(UUID organizationId);

	Optional<MktProviderLead> findByOrganizationIdAndNpi(UUID organizationId, String npi);

	List<MktProviderLead> findByOrganizationIdAndNpiIn(UUID organizationId, Collection<String> npis);
}
