package com.crm.crm_backend.marketing.application;

import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;

/**
 * Background work: opt-out / help words in incoming texts, texts held for quiet hours, scheduled
 * campaigns and automations. Each part runs on its own so one failure does not stop the rest.
 */
@Component
public class MarketingJobs {

	private static final Logger log = LoggerFactory.getLogger(MarketingJobs.class);

	private final KeywordService keywords;
	private final Dispatcher dispatcher;
	private final CampaignService campaigns;
	private final AutomationService automations;
	private final boolean enabled;

	public MarketingJobs(KeywordService keywords, Dispatcher dispatcher, CampaignService campaigns, AutomationService automations,
			@Value("${marketing.jobs-enabled:true}") boolean enabled) {
		this.keywords = keywords;
		this.dispatcher = dispatcher;
		this.campaigns = campaigns;
		this.automations = automations;
		this.enabled = enabled;
	}

	@ScheduledJob(key = "marketing", name = "Campaigns and automations", group = "Marketing", every = "${marketing.jobs-interval-ms:60000}",
			about = "Answers STOP, START and HELP texts, and sends campaigns and automations.")
	public void tick() {
		if (!enabled) {
			return;
		}
		Instant now = Instant.now();
		try {
			JobRun.ok(keywords.processInbound());
		} catch (RuntimeException e) {
			JobRun.failed(e);
			log.warn("Marketing keyword job failed: {}", e.getMessage());
		}
		try {
			JobRun.ok(campaigns.sendScheduled(now));
		} catch (RuntimeException e) {
			JobRun.failed(e);
			log.warn("Scheduled campaign job failed: {}", e.getMessage());
		}
		try {
			JobRun.ok(dispatcher.sendDue(now));
		} catch (RuntimeException e) {
			JobRun.failed(e);
			log.warn("Quiet-hours send job failed: {}", e.getMessage());
		}
		try {
			JobRun.ok(automations.runAll(now));
		} catch (RuntimeException e) {
			JobRun.failed(e);
			log.warn("Automation job failed: {}", e.getMessage());
		}
	}
}
