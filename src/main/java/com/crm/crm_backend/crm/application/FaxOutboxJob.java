package com.crm.crm_backend.crm.application;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.jobs.application.ScheduledJob;

/** Runs the fax outbox every few seconds (turned off in tests, which call it directly). */
@Component
@ConditionalOnProperty(name = "ringcentral.fax-job-enabled", havingValue = "true", matchIfMissing = true)
public class FaxOutboxJob {

	private final FaxOutbox outbox;

	public FaxOutboxJob(FaxOutbox outbox) {
		this.outbox = outbox;
	}

	@ScheduledJob(key = "fax-send", name = "Send faxes", group = "Patient Access", every = "${ringcentral.fax-interval-ms:10000}",
			about = "Sends waiting faxes and checks if they arrived.")
	public void run() {
		outbox.tick();
	}
}
