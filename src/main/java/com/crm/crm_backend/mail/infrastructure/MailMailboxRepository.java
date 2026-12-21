package com.crm.crm_backend.mail.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.mail.domain.MailMailbox;

public interface MailMailboxRepository extends JpaRepository<MailMailbox, UUID> {

	Optional<MailMailbox> findByConnectionId(UUID connectionId);

	List<MailMailbox> findByOrganizationIdAndUserIdOrderByProviderAsc(UUID organizationId, UUID userId);

	/** Every team mailbox of a practice. */
	List<MailMailbox> findByOrganizationIdAndTeamTrueOrderByNameAsc(UUID organizationId);
}
