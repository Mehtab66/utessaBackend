package com.crm.crm_backend.calendar.application;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.calendar.domain.CalCalendar;
import com.crm.crm_backend.calendar.infrastructure.CalCalendarRepository;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;

/**
 * Push side of the Google sync: every few seconds, syncs calendars that Google said have changed; every 15 minutes,
 * opens or renews push channels. Old notices are pruned daily.
 */
@Component
public class GooglePushJob {

	private static final Logger log = LoggerFactory.getLogger(GooglePushJob.class);

	private final GoogleConfig config;
	private final GooglePushService push;
	private final GoogleSyncService sync;
	private final CalCalendarRepository calendars;
	private final JdbcTemplate jdbc;
	private final boolean enabled;
	private final AtomicBoolean syncing = new AtomicBoolean(false);
	private final AtomicBoolean renewing = new AtomicBoolean(false);

	public GooglePushJob(GoogleConfig config, GooglePushService push, GoogleSyncService sync, CalCalendarRepository calendars,
			JdbcTemplate jdbc, @Value("${google.sync-enabled:true}") boolean enabled) {
		this.config = config;
		this.push = push;
		this.sync = sync;
		this.calendars = calendars;
		this.jdbc = jdbc;
		this.enabled = enabled;
	}

	@ScheduledJob(key = "google-changes", name = "Google changes", group = "Calendar and email", every = "${google.push-tick-ms:5000}",
			about = "Updates a calendar as soon as Google reports a change.")
	public void syncRequested() {
		if (!enabled || !config.isConfigured() || !syncing.compareAndSet(false, true)) {
			return;
		}
		try {
			runRequested(Instant.now());
		} finally {
			syncing.set(false);
		}
	}

	/** Syncs each calendar Google flagged. Public for tests. */
	public int runRequested(Instant now) {
		int done = 0;
		for (UUID id : calendars.findSyncRequested()) {
			CalCalendar cal = calendars.findById(id).orElse(null);
			if (cal == null) {
				continue;
			}
			if (cal.getNextSyncAfter() != null && cal.getNextSyncAfter().isAfter(now)) {
				// Backing off after errors (for example Google's rate limit): the request waits.
				continue;
			}
			// Cleared first: a notice that arrives during the sync flags the calendar again.
			calendars.clearSyncRequest(id, Instant.now());
			try {
				var outcome = sync.syncCalendar(id);
				if (outcome.skipped() && cal.isShown()) {
					// Another sync was running and may have started before this change.
					calendars.requestSync(id, Instant.now());
				} else {
					done++;
					JobRun.ok(1);
				}
			} catch (RuntimeException ex) {
				JobRun.problem(null, ex);
				log.warn("Google push sync failed for calendar {}: {}", id, ex.toString());
			}
		}
		return done;
	}

	@ScheduledJob(key = "google-notices-renew", name = "Google notice renewal", group = "Calendar and email", every = "${google.push-renew-ms:900000}",
			about = "Keeps Google reporting changes.")
	public void renew() {
		if (!enabled || !config.isConfigured() || !renewing.compareAndSet(false, true)) {
			return;
		}
		try {
			int opened = push.renewDue(Instant.now());
			JobRun.ok(opened);
			if (opened > 0) {
				log.info("Google push: {} channel(s) opened or renewed", opened);
			}
		} catch (RuntimeException ex) {
			JobRun.failed(ex);
			log.warn("Google push renewal failed: {}", ex.toString());
		} finally {
			renewing.set(false);
		}
	}

	/** Daily: notices are only needed for a short while (repeats arrive within minutes). */
	@ScheduledJob(key = "google-notices-cleanup", name = "Google notice clean-up", group = "Calendar and email", cron = "${google.push-prune-cron:0 25 4 * * *}",
			about = "Removes notices older than 7 days.")
	public void prune() {
		JobRun.ok(jdbc.update("delete from cal_push_notifications where received_at < ?",
				java.sql.Timestamp.from(Instant.now().minus(Duration.ofDays(7)))));
	}
}
