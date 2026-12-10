package com.crm.crm_backend.team.application;

import java.util.UUID;

/** Published inside the accept transaction, after the new person's membership is saved. */
public record InvitationAcceptedEvent(UUID organizationId, UUID userId, String email, UUID invitedBy) {
}
