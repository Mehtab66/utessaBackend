package com.crm.crm_backend.calendar.application;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.calendar.infrastructure.CalEventRepository;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;

/**
 * Retries meeting changes Google could not take at once (1 min, 5 min, 30 min, 2 h, then FAILED with a Retry
 * button) and checks again on Meet links Google was still making. Runs every minute.
 */
@Component
public class GoogleWriteJob {

	private static final Logger log = LoggerFactory.getLogger(GoogleWriteJob.class);
	private static final int BATCH = 100;

	private final GoogleConfig config;
	private final GoogleMeetingService meetings;
	private final CalEventRepository events;
	private final boolean enabled;
	private final AtomicBoolean running = new AtomicBoolean(false);

	public GoogleWriteJob(GoogleConfig config, GoogleMeetingService meetings, CalEventRepository events,
			@Value("${google.sync-enabled:true}") boolean enabled) {
		this.config = config;
		this.meetings = meetings;
		this.events = events;
		this.enabled = enabled;
	}

	@ScheduledJob(key = "google-meetings", name = "Send meetings to Google", group = "Calendar and email", every = "${google.write-tick-ms:60000}",
			about = "Tries meetings again that were not saved in Google, and checks Meet links.")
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

	/** One pass. Public for tests. */
	public void runOnce(Instant now) {
		events.findDueWrites(now).stream().limit(BATCH).forEach(id -> {
			try {
				meetings.send(id, true);
				JobRun.ok(1);
			} catch (RuntimeException ex) {
				JobRun.problem(null, ex);
				log.warn("Google write retry failed for event {}: {}", id, ex.toString());
			}
		});
		events.findPendingMeet().stream().limit(BATCH).forEach(id -> {
			try {
				meetings.checkMeet(id);
				JobRun.ok(1);
			} catch (RuntimeException ex) {
				JobRun.problem(null, ex);
				log.warn("Meet link check failed for event {}: {}", id, ex.toString());
			}
		});
	}
}
