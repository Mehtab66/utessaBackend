package com.crm.crm_backend.calendar.application;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.calendar.domain.CalCalendar;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.infrastructure.CalCalendarRepository;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;

/** Reads every connected person's shown Outlook calendars again every 10 minutes (Microsoft → Utessa). */
@Component
public class MicrosoftSyncJob {

	private static final Logger log = LoggerFactory.getLogger(MicrosoftSyncJob.class);

	private final MicrosoftConfig config;
	private final MicrosoftCalendarService service;
	private final CalConnectionRepository connections;
	private final CalCalendarRepository calendars;
	private final boolean enabled;
	private final Duration pollEvery;
	private final AtomicBoolean running = new AtomicBoolean(false);

	public MicrosoftSyncJob(MicrosoftConfig config, MicrosoftCalendarService service, CalConnectionRepository connections,
			CalCalendarRepository calendars, @Value("${microsoft.sync-enabled:true}") boolean enabled,
			@Value("${microsoft.poll-interval-ms:600000}") long pollIntervalMs) {
		this.config = config;
		this.service = service;
		this.connections = connections;
		this.calendars = calendars;
		this.enabled = enabled;
		this.pollEvery = Duration.ofMillis(Math.max(60_000, pollIntervalMs));
	}

	@ScheduledJob(key = "microsoft-calendars", name = "Microsoft calendar check", group = "Calendar and email", every = "${microsoft.sync-tick-ms:60000}",
			about = "Updates Outlook calendars that are due.")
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
		for (CalConnection c : connections.findByProviderAndStatus(CalConnection.PROVIDER_MICROSOFT, CalConnection.CONNECTED)) {
			for (CalCalendar cal : calendars.findByConnectionIdAndShownTrue(c.getId())) {
				boolean waiting = cal.getNextSyncAfter() != null && cal.getNextSyncAfter().isAfter(now);
				boolean fresh = cal.getLastSyncedAt() != null && cal.getLastSyncedAt().plus(pollEvery).isAfter(now);
				if (waiting || fresh) {
					continue;
				}
				try {
					if (!service.syncCalendar(cal.getId()).skipped()) {
						synced++;
						JobRun.ok(1);
					}
				} catch (RuntimeException ex) {
					JobRun.problem(c.getOrganizationId(), ex);
					log.warn("Outlook sync failed for calendar {}: {}", cal.getId(), ex.toString());
				}
			}
		}
		return synced;
	}
}
