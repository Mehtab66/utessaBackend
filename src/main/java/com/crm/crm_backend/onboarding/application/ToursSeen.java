package com.crm.crm_backend.onboarding.application;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Which welcome tours a person has already seen, so each tour shows only once on any device.
 * Tour ids: "welcome" (the tour after signup) or a module id (crm, ops, mkt, tc, pm).
 */
@Component
public class ToursSeen {

	public static final Set<String> TOURS = Set.of("welcome", "crm", "ops", "mkt", "tc", "pm");

	private final JdbcTemplate jdbc;

	public ToursSeen(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	public Set<String> list(UUID userId) {
		if (userId == null) {
			return Set.of();
		}
		return new LinkedHashSet<>(jdbc.queryForList(
				"SELECT tour_id FROM user_tours_seen WHERE user_id = ? ORDER BY seen_at", String.class, userId));
	}

	/** Marks the given tours as seen (unknown ids are ignored) and returns everything seen so far. */
	public Set<String> mark(UUID userId, Collection<String> tours) {
		if (tours != null) {
			for (String tour : tours) {
				if (tour != null && TOURS.contains(tour)) {
					jdbc.update("INSERT INTO user_tours_seen (user_id, tour_id) VALUES (?, ?) ON CONFLICT DO NOTHING", userId, tour);
				}
			}
		}
		return list(userId);
	}
}
