package com.crm.crm_backend.crm.application;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Looks for new faxes every minute (turned off in tests, which call the receiver directly). */
@Component
@ConditionalOnProperty(name = "ringcentral.fax-job-enabled", havingValue = "true", matchIfMissing = true)
public class FaxReceiverJob {

	private final FaxReceiver receiver;

	public FaxReceiverJob(FaxReceiver receiver) {
		this.receiver = receiver;
	}

	@Scheduled(initialDelayString = "25000", fixedDelayString = "${ringcentral.fax-receive-interval-ms:60000}")
	public void run() {
		receiver.tick();
	}
}
