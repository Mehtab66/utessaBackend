package com.crm.crm_backend.team.application;

import java.util.UUID;

/** Published inside the remove transaction, after the person's membership is deleted. */
public record MemberRemovedEvent(UUID organizationId, UUID userId, UUID removedBy) {
}
