package com.crm.crm_backend.identity.application;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Whether a practice requires two-step sign-in, and whether a person has it on. Read on every
 * request, so both answers are kept in memory and dropped whenever they change.
 */
@Component
public class TwoStepPolicy {

	private final JdbcTemplate jdbc;
	private final Map<UUID, Boolean> orgRequires = new ConcurrentHashMap<>();
	private final Map<UUID, Boolean> userHasIt = new ConcurrentHashMap<>();

	public TwoStepPolicy(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	public boolean required(UUID organizationId) {
		if (organizationId == null) {
			return false;
		}
		return orgRequires.computeIfAbsent(organizationId, id -> {
			List<Boolean> rows = jdbc.queryForList("SELECT require_two_step FROM organizations WHERE id = ?", Boolean.class, id);
			return !rows.isEmpty() && Boolean.TRUE.equals(rows.get(0));
		});
	}

	public boolean enabled(UUID userId) {
		return userHasIt.computeIfAbsent(userId, id -> {
			List<Boolean> rows = jdbc.queryForList("SELECT totp_secret_enc IS NOT NULL FROM users WHERE id = ?", Boolean.class, id);
			return !rows.isEmpty() && Boolean.TRUE.equals(rows.get(0));
		});
	}

	/** True when the practice requires two-step and the person hasn't set it up yet. */
	public boolean mustSetUp(UUID userId, UUID organizationId) {
		return userId != null && required(organizationId) && !enabled(userId);
	}

	public void evictOrg(UUID organizationId) {
		orgRequires.remove(organizationId);
	}

	public void evictUser(UUID userId) {
		userHasIt.remove(userId);
	}
}
