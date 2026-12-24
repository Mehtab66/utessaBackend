package com.crm.crm_backend.calendar.application;

import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;

/**
 * Looks for Google Meet transcripts of meetings that asked for AI notes (first 5 minutes after the end, then every
 * 10 to 30 minutes for a day), and removes transcript text past the practice's keep date. Runs every 5 minutes.
 * A Workspace Events subscription could replace the polling later; the result is the same.
 */
@Component
public class MeetingNotesJob {

	private static final Logger log = LoggerFactory.getLogger(MeetingNotesJob.class);
	private static final int BATCH = 50;

	private final GoogleConfig config;
	private final MeetingNotesService notes;
	private final boolean enabled;
	private final AtomicBoolean running = new AtomicBoolean(false);

	public MeetingNotesJob(GoogleConfig config, MeetingNotesService notes, @Value("${google.sync-enabled:true}") boolean enabled) {
		this.config = config;
		this.notes = notes;
		this.enabled = enabled;
	}

	@ScheduledJob(key = "meeting-notes", name = "Meeting notes", group = "Calendar and email", every = "${google.notes-tick-ms:300000}",
			about = "Prepares AI meeting notes and removes transcripts past their keep date.")
	public void run() {
		if (!enabled || !running.compareAndSet(false, true)) {
			return;
		}
		try {
			runOnce();
		} finally {
			running.set(false);
		}
	}

	/** One pass. Public for tests. */
	public void runOnce() {
		if (config.isConfigured()) {
			notes.due().stream().limit(BATCH).forEach(id -> {
				try {
					notes.process(id, false);
					JobRun.ok(1);
				} catch (RuntimeException ex) {
					JobRun.problem(null, ex);
					log.warn("AI meeting notes check failed for event {}: {}", id, ex.toString());
				}
			});
		}
		int cleared = notes.clearExpiredTranscripts();
		JobRun.ok(cleared);
		if (cleared > 0) {
			log.info("Removed {} meeting transcripts past their keep date", cleared);
		}
	}
}
