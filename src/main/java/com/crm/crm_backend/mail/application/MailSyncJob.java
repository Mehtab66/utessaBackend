package com.crm.crm_backend.mail.application;

import java.util.ArrayList;
import java.util.List;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;
import com.crm.crm_backend.mail.domain.MailMailbox;

/** Reads new mail for every connected mailbox every 5 minutes (every 15 after an error). */
@Component
public class MailSyncJob {

	private static final Logger log = LoggerFactory.getLogger(MailSyncJob.class);
	private static final Duration AFTER_ERROR = Duration.ofMinutes(15);

	private final MailSyncService sync;
	private final CalConnectionRepository connections;
	private final boolean enabled;
	private final Duration pollEvery;
	private final AtomicBoolean running = new AtomicBoolean(false);

	public MailSyncJob(MailSyncService sync, CalConnectionRepository connections,
			@Value("${mail.sync-enabled:true}") boolean enabled,
			@Value("${mail.poll-interval-ms:300000}") long pollIntervalMs) {
		this.sync = sync;
		this.connections = connections;
		this.enabled = enabled;
		this.pollEvery = Duration.ofMillis(Math.max(60_000, pollIntervalMs));
	}

	@ScheduledJob(key = "email-inbox", name = "Email inbox", group = "Calendar and email", every = "${mail.sync-tick-ms:60000}",
			about = "Brings new email into the Inbox.")
	public void run() {
		if (!enabled || !running.compareAndSet(false, true)) {
			return;
		}
		try {
			runOnce(Instant.now());
		} finally {
			running.set(false);
		}
	}

	/** Syncs every mailbox that is due. Public for tests. */
	public int runOnce(Instant now) {
		int synced = 0;
		List<CalConnection> all = new ArrayList<>();
		for (String provider : new String[] { CalConnection.PROVIDER_GOOGLE, CalConnection.PROVIDER_MICROSOFT }) {
			all.addAll(connections.findByProviderAndStatus(provider, CalConnection.CONNECTED));
		}
		// Shared team mailboxes too.
		all.addAll(connections.findTeamByStatus(CalConnection.CONNECTED));
		{
			for (CalConnection c : all) {
				if (!MailSyncService.hasMail(c)) {
					continue;
				}
				try {
					MailMailbox box = sync.ensureMailbox(c);
					if (box == null) {
						continue;
					}
					Duration wait = MailMailbox.ERROR.equals(box.getSyncStatus()) ? AFTER_ERROR : pollEvery;
					if (box.getLastSyncedAt() != null && box.getLastSyncedAt().plus(wait).isAfter(now)) {
						continue;
					}
					if (!sync.sync(box.getId()).skipped()) {
						synced++;
						JobRun.ok(1);
					}
				} catch (RuntimeException ex) {
					JobRun.problem(c.getOrganizationId(), ex);
					log.warn("Mail sync failed for connection {}: {}", c.getId(), ex.toString());
				}
			}
		}
		return synced;
	}
}
