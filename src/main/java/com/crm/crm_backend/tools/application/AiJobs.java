package com.crm.crm_backend.tools.application;

import java.sql.Date;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** The monthly limit for AI that Utessa uses by itself. What a person asks for never counts and never stops. */
@Component
public class AiJobs {

	private final AiClient ai;
	private final JdbcTemplate jdbc;
	private final int limit;

	public AiJobs(AiClient ai, JdbcTemplate jdbc, @Value("${assistant.jobs-monthly-limit:300}") int limit) {
		this.ai = ai;
		this.jdbc = jdbc;
		this.limit = limit;
	}

	/**
	 * Call right before asking the AI. False when AI is not set up, the practice did not confirm the BAA, or its
	 * month is used up. True counts one use.
	 */
	public boolean take(UUID org) {
		return limit > 0 && ai.status(org).ready() && jdbc.update("""
				INSERT INTO ai_job_use (organization_id, month, used) VALUES (?, ?, 1)
				ON CONFLICT (organization_id, month) DO UPDATE SET used = ai_job_use.used + 1 WHERE ai_job_use.used < ?
				""", org, Date.valueOf(LocalDate.now(ZoneId.of("America/New_York")).withDayOfMonth(1)), limit) == 1;
	}
}
