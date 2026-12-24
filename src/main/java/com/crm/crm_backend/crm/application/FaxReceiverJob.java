package com.crm.crm_backend.crm.application;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.jobs.application.ScheduledJob;

/** Looks for new faxes every minute (turned off in tests, which call the receiver directly). */
@Component
@ConditionalOnProperty(name = "ringcentral.fax-job-enabled", havingValue = "true", matchIfMissing = true)
public class FaxReceiverJob {

	private final FaxReceiver receiver;

	public FaxReceiverJob(FaxReceiver receiver) {
		this.receiver = receiver;
	}

	@ScheduledJob(key = "fax-receive", name = "Receive faxes", group = "Patient Access", every = "${ringcentral.fax-receive-interval-ms:60000}",
			about = "Brings new faxes into the Faxes page.")
	public void run() {
		receiver.tick();
	}
}
