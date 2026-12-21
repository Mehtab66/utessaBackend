package com.crm.crm_backend.crm.application;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs the fax outbox every few seconds (turned off in tests, which call it directly). */
@Component
@ConditionalOnProperty(name = "ringcentral.fax-job-enabled", havingValue = "true", matchIfMissing = true)
public class FaxOutboxJob {

	private final FaxOutbox outbox;

	public FaxOutboxJob(FaxOutbox outbox) {
		this.outbox = outbox;
	}

	@Scheduled(initialDelayString = "15000", fixedDelayString = "${ringcentral.fax-interval-ms:10000}")
	public void run() {
		outbox.tick();
	}
}
