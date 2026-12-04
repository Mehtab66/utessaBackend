package com.crm.crm_backend.team.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.team.domain.Invitation;

public interface InvitationRepository extends JpaRepository<Invitation, UUID> {

	Optional<Invitation> findByTokenHash(String tokenHash);

	Optional<Invitation> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<Invitation> findByOrganizationIdAndAcceptedAtIsNullAndCancelledAtIsNullOrderByCreatedAtDesc(UUID organizationId);
}
