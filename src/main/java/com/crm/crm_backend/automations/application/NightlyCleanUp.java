package com.crm.crm_backend.automations.application;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.JobRunner;
import com.crm.crm_backend.jobs.application.ScheduledJob;

/**
 * Removes what nobody needs any more. Never patients, faxes, referrals, documents, texts, time records, payroll or
 * audit logs.
 */
@Component
public class NightlyCleanUp {

	private final JdbcTemplate jdbc;
	private final JobRunner jobs;

	public NightlyCleanUp(JdbcTemplate jdbc, JobRunner jobs) {
		this.jdbc = jdbc;
		this.jobs = jobs;
	}

	@ScheduledJob(key = "clean-up", name = "Nightly clean-up", group = "All practices", cron = "0 0 3 * * *",
			about = "Removes old job history, expired password links, ended sign-ins and old automation messages.")
	public void run() {
		JobRun.ok(jobs.prune());
		JobRun.ok(jdbc.update("DELETE FROM password_reset_tokens WHERE expires_at < NOW() - INTERVAL '7 days'"));
		JobRun.ok(jdbc.update("DELETE FROM user_sessions WHERE LEAST(ended_at, expires_at) < NOW() - INTERVAL '90 days'"));
		JobRun.ok(jdbc.update("DELETE FROM automation_emails WHERE status <> 'QUEUED' AND created_at < NOW() - INTERVAL '90 days'"));
		JobRun.ok(jdbc.update("DELETE FROM automation_alerts WHERE created_at < NOW() - INTERVAL '90 days'"));
	}
}
