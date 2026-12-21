package com.crm.crm_backend.crm.application;

import java.time.Instant;
import java.time.LocalDate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.domain.Referral;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.crm.infrastructure.ReferralRepository;
import com.crm.crm_backend.shared.tenant.TenantContext;

/** A task for the owner of every referral that is late. One task per missed date. */
@Component
public class ReferralReminders {

	private static final Logger log = LoggerFactory.getLogger(ReferralReminders.class);

	private final ReferralRepository repository;
	private final PatientRepository patients;
	private final TaskService tasks;
	private final TransactionTemplate tx;

	@Value("${referrals.reminders-enabled:true}")
	private boolean enabled;

	public ReferralReminders(ReferralRepository repository, PatientRepository patients, TaskService tasks, PlatformTransactionManager tm) {
		this.repository = repository;
		this.patients = patients;
		this.tasks = tasks;
		this.tx = new TransactionTemplate(tm);
	}

	@Scheduled(initialDelayString = "60000", fixedDelayString = "${referrals.reminder-interval-ms:1800000}")
	public void scheduled() {
		if (enabled) {
			run();
		}
	}

	public void run() {
		for (Referral late : repository.findByDueOnBefore(LocalDate.now())) {
			if (!due(late)) {
				continue;
			}
			TenantContext.set(late.getOrganizationId(), null, null);
			try {
				tx.executeWithoutResult(s -> repository.lock(late.getId(), late.getOrganizationId()).filter(ReferralReminders::due).ifPresent(r -> {
					String name = patients.findById(r.getPatientId()).map(Patient::getFullName).orElse("a patient");
					tasks.createSystemTask(null, r.getPatientId(), null, r.getId(),
							TaskService.REFERRAL_PREFIX + name + ". " + ReferralTimes.nextStep(r), "FOLLOW_UP", r.getPriority(), Instant.now(),
							r.getAssignedUserId());
					r.setRemindedDueOn(r.getDueOn());
					repository.save(r);
				}));
			} catch (RuntimeException ex) {
				log.warn("Reminder for referral {} failed: {}", late.getId(), ex.getMessage());
			} finally {
				TenantContext.clear();
			}
		}
	}

	private static boolean due(Referral r) {
		return r.isOverdue() && !r.getDueOn().equals(r.getRemindedDueOn());
	}
}
