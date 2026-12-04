package com.crm.crm_backend.identity.application;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Records when a person last used the app, for "Last active" on the Team page. Called on every
 * signed-in request, but writes to the database at most once per {@link #INTERVAL} per person.
 */
@Component
public class LastSeenTracker {

	static final Duration INTERVAL = Duration.ofMinutes(5);
	private static final Logger log = LoggerFactory.getLogger(LastSeenTracker.class);

	private final JdbcTemplate jdbc;
	private final Map<UUID, Instant> lastWrite = new ConcurrentHashMap<>();

	public LastSeenTracker(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	public void touch(UUID userId) {
		if (userId == null) {
			return;
		}
		Instant now = Instant.now();
		Instant prev = lastWrite.get(userId);
		if (prev != null && prev.plus(INTERVAL).isAfter(now)) {
			return;
		}
		lastWrite.put(userId, now);
		try {
			jdbc.update("UPDATE users SET last_seen_at = ? WHERE id = ?", Timestamp.from(now), userId);
		} catch (RuntimeException ex) {
			// Never block a request over a "last active" time
			log.debug("Could not record last seen for {}", userId, ex);
		}
	}
}
