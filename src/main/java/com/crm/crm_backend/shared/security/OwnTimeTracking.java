package com.crm.crm_backend.shared.security;

import java.util.UUID;

/** Whether a person tracks their own time in the time clock (owners can be left out). */
public interface OwnTimeTracking {

	boolean tracksOwnTime(UUID organizationId, String role);
}
