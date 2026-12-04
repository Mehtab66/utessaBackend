package com.crm.crm_backend.organization.application;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Service;

import com.crm.crm_backend.organization.infrastructure.MembershipRepository;

/**
 * The live practice role of a signed-in user, read from memberships (not from the session token),
 * so a role change or removal takes effect on the very next request. Cached for a few seconds;
 * the team service evicts an entry the moment it changes it.
 */
@Service
public class MembershipAccess {

	private static final Duration TTL = Duration.ofSeconds(15);

	private record Key(UUID userId, UUID orgId) {
	}

	/** A person's live access: their built-in role, and the practice's added role when they have one. */
	public record Access(String role, UUID customRoleId) {
	}

	private record Cached(Optional<Access> access, Instant at) {
	}

	private final MembershipRepository memberships;
	private final Map<Key, Cached> cache = new ConcurrentHashMap<>();

	public MembershipAccess(MembershipRepository memberships) {
		this.memberships = memberships;
	}

	/** The user's current role in the practice, or empty when they are no longer a member. */
	public Optional<String> currentRole(UUID userId, UUID orgId) {
		return current(userId, orgId).map(Access::role);
	}

	/** The user's current role and added role in the practice, or empty when they are no longer a member. */
	public Optional<Access> current(UUID userId, UUID orgId) {
		Key key = new Key(userId, orgId);
		Instant now = Instant.now();
		Cached c = cache.get(key);
		if (c != null && c.at().plus(TTL).isAfter(now)) {
			return c.access();
		}
		Optional<Access> access = memberships.findByUserIdAndOrganizationId(userId, orgId)
				.map(m -> new Access(m.getRole().name(), m.getCustomRoleId()));
		cache.put(key, new Cached(access, now));
		return access;
	}

	/** Forget every cached entry of a practice (after an added role is deleted or people are moved). */
	public void evictOrganization(UUID orgId) {
		cache.keySet().removeIf(k -> k.orgId().equals(orgId));
	}

	public void evict(UUID userId, UUID orgId) {
		cache.remove(new Key(userId, orgId));
	}
}
