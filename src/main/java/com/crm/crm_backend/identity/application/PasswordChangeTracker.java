package com.crm.crm_backend.identity.application;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Remembers when each person last reset their password, so sessions started before that are signed out.
 * Looked up once per person, then kept in memory.
 */
@Component
public class PasswordChangeTracker {

	private final JdbcTemplate jdbc;
	private final Map<UUID, Optional<Instant>> cache = new ConcurrentHashMap<>();

	public PasswordChangeTracker(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** True when the session was started before the last password reset. */
	public boolean isStale(UUID userId, Date issuedAt) {
		if (userId == null || issuedAt == null) {
			return false;
		}
		Optional<Instant> changed = cache.computeIfAbsent(userId, this::load);
		// Tokens carry whole seconds, so compare at that precision
		return changed.map(c -> issuedAt.toInstant().getEpochSecond() < c.getEpochSecond()).orElse(false);
	}

	public void changed(UUID userId, Instant at) {
		cache.put(userId, Optional.of(at));
	}

	private Optional<Instant> load(UUID userId) {
		List<Timestamp> rows = jdbc.queryForList("SELECT password_changed_at FROM users WHERE id = ?", Timestamp.class, userId);
		return rows.isEmpty() || rows.get(0) == null ? Optional.empty() : Optional.of(rows.get(0).toInstant());
	}
}
