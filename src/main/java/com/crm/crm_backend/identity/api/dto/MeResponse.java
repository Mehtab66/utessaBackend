package com.crm.crm_backend.identity.api.dto;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

public record MeResponse(
		UUID userId,
		String email,
		String fullName,
		boolean emailVerified,
		boolean superAdmin,
		UUID organizationId,
		String organizationName,
		String role,
		Instant trialStartsAt,
		Instant trialEndsAt,
		boolean onboardingDone,
		Set<String> enabledServices,
		/** What this person's role may use in the practice (the practice's role settings). */
		Set<String> permissions,
		/** The person's role key: a built-in role name, or the id of a role the practice added. */
		String roleKey,
		/** The role's name as the practice shows it. */
		String roleName,
		/** Modules the practice's plan or trial allows right now (crm, ops, mkt, tc). */
		Set<String> entitledModules,
		/** False for an owner when the practice doesn't track the owner's time: hide "My time" pages. */
		boolean tracksOwnTime,
		/** Welcome tours this person has already seen ("welcome" or a module id). */
		Set<String> toursSeen,
		/** The practice requires two-step sign-in and this person hasn't set it up: only the setup screen works. */
		boolean twoStepSetupRequired,
		/** No paid plan for Patient Access: only its referral pages work. */
		boolean referralsOnly,
		/** Pages the role may use but the practice hasn't paid for: shown with a crown and a short preview. */
		Set<String> lockedPages,
		/** The practice's short name, used in its web address; null for platform staff. Only a label, never an access check. */
		String organizationSlug
) {
}
