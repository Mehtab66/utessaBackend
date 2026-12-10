package com.crm.crm_backend.timeclock.application;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.timeclock.infrastructure.PtoPolicyRepository;

/**
 * Time off work nobody has to remember, checked every hour:
 * <ul>
 * <li>next year's company holidays are added (on the right dates);</li>
 * <li>"fixed hours each year" policies grant the new year's hours (part of a year for new hires);</li>
 * <li>at the start of a policy year, hours over the carryover limit expire.</li>
 * </ul>
 * Everything is keyed by year, so a run that repeats changes nothing.
 */
@Component
public class TimeOffJobs {

	private static final Logger log = LoggerFactory.getLogger(TimeOffJobs.class);

	private final HolidayService holidays;
	private final BalanceService balances;
	private final PtoPolicyRepository policies;
	private final TcSupport support;
	private final AutoScheduleService schedule;
	private final AtomicBoolean running = new AtomicBoolean(false);

	public TimeOffJobs(HolidayService holidays, BalanceService balances, PtoPolicyRepository policies, TcSupport support,
			AutoScheduleService schedule) {
		this.schedule = schedule;
		this.holidays = holidays;
		this.balances = balances;
		this.policies = policies;
		this.support = support;
	}

	@Scheduled(initialDelayString = "60000", fixedDelayString = "${timeclock.timeoff-jobs-interval-ms:3600000}")
	public void run() {
		if (!running.compareAndSet(false, true)) {
			return;
		}
		try {
			try {
				int added = holidays.rollForward(LocalDate.now(ZoneOffset.UTC));
				if (added > 0) {
					log.info("Added {} company holidays for next year", added);
				}
			} catch (RuntimeException e) {
				log.warn("Adding next year's holidays failed: {}", e.getMessage());
			}
			for (UUID org : policies.organizations()) {
				try {
					BalanceService.YearResult r = balances.runYear(org, LocalDate.now(TcSupport.zone(support.settings(org))));
					if (r.granted() + r.expired() > 0) {
						log.info("Time off year for practice {}: {} grants, {} expiries", org, r.granted(), r.expired());
					}
				} catch (RuntimeException e) {
					log.warn("Time off year run failed for practice {}: {}", org, e.getMessage());
				}
			}
			// Keep repeating shift patterns filled a few weeks ahead.
			for (UUID org : schedule.organizationsWithPatterns()) {
				try {
					int made = schedule.fillAhead(org);
					if (made > 0) {
						log.info("Made {} shifts from repeating patterns for practice {}", made, org);
					}
				} catch (RuntimeException e) {
					log.warn("Filling the schedule from patterns failed for practice {}: {}", org, e.getMessage());
				}
			}
		} finally {
			running.set(false);
		}
	}
}
