package com.crm.crm_backend.crm.application;

import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;

import com.crm.crm_backend.billing.application.EntitlementService;
import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.crm.domain.RcConnection;
import com.crm.crm_backend.crm.infrastructure.RcConnectionRepository;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;

/**
 * Pulls every connected staff member's RingCentral call log and inbound texts on a timer, so
 * missed calls get logged, a call-back task and the auto-text even when nobody has Utessa open.
 * (RingCentral webhooks need a public HTTPS address, which a local install doesn't have.)
 */
@Configuration
public class RingCentralSyncJob {

	private static final Logger log = LoggerFactory.getLogger(RingCentralSyncJob.class);

	private final RingCentralConfig config;
	private final RcConnectionRepository connections;
	private final RingCentralService service;
	private final EntitlementService entitlements;
	private final AtomicBoolean running = new AtomicBoolean(false);

	public RingCentralSyncJob(RingCentralConfig config, RcConnectionRepository connections, RingCentralService service,
			EntitlementService entitlements) {
		this.entitlements = entitlements;
		this.config = config;
		this.connections = connections;
		this.service = service;
	}

	@ScheduledJob(key = "calls-and-texts", name = "Calls and texts", group = "Patient Access", every = "${ringcentral.sync-interval-ms:45000}",
			about = "Brings in calls, voicemails and texts, and answers missed calls.")
	public void run() {
		if (!config.isConfigured() || !running.compareAndSet(false, true)) {
			return;
		}
		try {
			for (RcConnection c : connections.findByStatus("CONNECTED")) {
				if (!entitlements.works(c.getOrganizationId(), BillingModule.CRM)) {
					continue;
				}
				try {
					var result = service.sync(c.getId());
					JobRun.ok(1);
					if (result.newCalls() > 0 || result.newTexts() > 0) {
						log.info("RingCentral sync: {} new calls ({} missed, {} auto-texts), {} new texts",
								result.newCalls(), result.missedCalls(), result.autoTexts(), result.newTexts());
					}
				} catch (RuntimeException ex) {
					JobRun.problem(c.getOrganizationId(), ex);
					log.warn("RingCentral sync failed for connection {}: {}", c.getId(), ex.getMessage());
				}
			}
		} finally {
			running.set(false);
		}
	}
}
