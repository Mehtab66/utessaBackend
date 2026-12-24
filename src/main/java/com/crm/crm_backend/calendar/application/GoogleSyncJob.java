package com.crm.crm_backend.calendar.application;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.calendar.domain.CalCalendar;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.infrastructure.CalCalendarRepository;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.calendar.infrastructure.CalEventRepository;
import com.crm.crm_backend.calendar.infrastructure.CalSyncLogRepository;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;

/**
 * Background Google sync. Each shown calendar is checked with Google's change-only sync every
 * {@code google.poll-interval-ms} (10 minutes by default), so changes made in Google show up even when nobody
 * has Utessa open. With push notifications (phase 4) this is a safety net, run hourly for calendars with a live channel. Also prunes old data daily.
 */
@Component
public class GoogleSyncJob {

	private static final Logger log = LoggerFactory.getLogger(GoogleSyncJob.class);
	/** Poll interval for calendars with a live push channel. */
	static final Duration PUSH_BACKSTOP = Duration.ofHours(1);

	private final GoogleConfig config;
	private final GoogleSyncService sync;
	private final CalConnectionRepository connections;
	private final CalCalendarRepository calendars;
	private final CalEventRepository events;
	private final CalSyncLogRepository syncLog;
	private final boolean enabled;
	private final Duration pollEvery;
	private final AtomicBoolean running = new AtomicBoolean(false);

	public GoogleSyncJob(GoogleConfig config, GoogleSyncService sync, CalConnectionRepository connections,
			CalCalendarRepository calendars, CalEventRepository events, CalSyncLogRepository syncLog,
			@Value("${google.sync-enabled:true}") boolean enabled,
			@Value("${google.poll-interval-ms:600000}") long pollIntervalMs) {
		this.config = config;
		this.sync = sync;
		this.connections = connections;
		this.calendars = calendars;
		this.events = events;
		this.syncLog = syncLog;
		this.enabled = enabled;
		this.pollEvery = Duration.ofMillis(Math.max(60_000, pollIntervalMs));
	}

	@ScheduledJob(key = "google-calendars", name = "Google calendar check", group = "Calendar and email", every = "${google.sync-tick-ms:60000}",
			about = "Updates Google calendars that are due.")
	public void run() {
		if (!enabled || !config.isConfigured() || !running.compareAndSet(false, true)) {
			return;
		}
		try {
			runOnce(Instant.now());
		} finally {
			running.set(false);
		}
	}

	/** Syncs every calendar that is due. Public for tests. */
	public int runOnce(Instant now) {
		int synced = 0;
		for (CalConnection c : connections.findByProviderAndStatus(CalConnection.PROVIDER_GOOGLE, CalConnection.CONNECTED)) {
			for (CalCalendar cal : calendars.findByConnectionIdAndShownTrue(c.getId())) {
				if (!isDue(cal, now)) {
					continue;
				}
				try {
					var outcome = sync.syncCalendar(cal.getId());
					if (!outcome.skipped()) {
						synced++;
						JobRun.ok(1);
					}
				} catch (RuntimeException ex) {
					JobRun.problem(c.getOrganizationId(), ex);
					log.warn("Google sync failed for calendar {}: {}", cal.getId(), ex.toString());
				}
			}
		}
		return synced;
	}

	public boolean isDue(CalCalendar cal, Instant now) {
		if (cal.getNextSyncAfter() != null && cal.getNextSyncAfter().isAfter(now)) {
			return false;
		}
		// With a live push channel Google tells Utessa about changes; the poll is only a backstop.
		Duration every = cal.hasLivePush(now) ? PUSH_BACKSTOP.compareTo(pollEvery) > 0 ? PUSH_BACKSTOP : pollEvery : pollEvery;
		return cal.getLastSyncedAt() == null || !cal.getLastSyncedAt().plus(every).isAfter(now);
	}

	/** Daily: drop Google events that ended more than 90 days ago, and sync logs older than 30 days. */
	@ScheduledJob(key = "calendar-cleanup", name = "Calendar clean-up", group = "Calendar and email", cron = "${google.prune-cron:0 20 4 * * *}",
			about = "Removes Google events older than 90 days and sync logs older than 30 days.")
	@Transactional
	public void prune() {
		int oldEvents = events.deleteEndedBefore(Instant.now().minus(GoogleSyncService.HISTORY));
		int oldLogs = syncLog.deleteOlderThan(Instant.now().minus(Duration.ofDays(30)));
		JobRun.ok(oldEvents + oldLogs);
		if (oldEvents + oldLogs > 0) {
			log.info("Calendar clean-up: {} old events, {} old sync log rows removed", oldEvents, oldLogs);
		}
	}
}
