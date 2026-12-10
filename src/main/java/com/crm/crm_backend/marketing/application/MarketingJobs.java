package com.crm.crm_backend.marketing.application;

import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Background work: opt-out / help words in incoming texts, texts held for quiet hours, scheduled
 * campaigns and automations. Each part runs on its own so one failure does not stop the rest.
 */
@Component
@EnableScheduling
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

	@Scheduled(initialDelayString = "40000", fixedDelayString = "${marketing.jobs-interval-ms:60000}")
	public void tick() {
		if (!enabled) {
			return;
		}
		Instant now = Instant.now();
		try {
			keywords.processInbound();
		} catch (RuntimeException e) {
			log.warn("Marketing keyword job failed: {}", e.getMessage());
		}
		try {
			campaigns.sendScheduled(now);
		} catch (RuntimeException e) {
			log.warn("Scheduled campaign job failed: {}", e.getMessage());
		}
		try {
			dispatcher.sendDue(now);
		} catch (RuntimeException e) {
			log.warn("Quiet-hours send job failed: {}", e.getMessage());
		}
		try {
			automations.runAll(now);
		} catch (RuntimeException e) {
			log.warn("Automation job failed: {}", e.getMessage());
		}
	}
}
