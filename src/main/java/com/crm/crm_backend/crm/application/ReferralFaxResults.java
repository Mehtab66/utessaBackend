package com.crm.crm_backend.crm.application;

import java.time.Instant;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.crm.domain.ActivityType;
import com.crm.crm_backend.crm.domain.Fax;
import com.crm.crm_backend.crm.domain.Priority;
import com.crm.crm_backend.crm.domain.Referral;
import com.crm.crm_backend.crm.domain.ReferralStatus;
import com.crm.crm_backend.crm.infrastructure.FaxRepository;
import com.crm.crm_backend.crm.infrastructure.ReferralRepository;

/** What a fax's final result means: moves the referral, writes the history line, and makes a task when it failed. */
@Component
public class ReferralFaxResults implements FaxOutbox.ResultListener {

	private final ReferralRepository repository;
	private final ReferralService referrals;
	private final FaxRepository faxes;
	private final TaskService tasks;
	private final CrmSupport support;
	private final ReferralShares shares;

	public ReferralFaxResults(ReferralRepository repository, ReferralService referrals, FaxRepository faxes, TaskService tasks, CrmSupport support,
			ReferralShares shares) {
		this.shares = shares;
		this.repository = repository;
		this.referrals = referrals;
		this.faxes = faxes;
		this.tasks = tasks;
		this.support = support;
	}

	@Override
	@Transactional
	public void faxFinished(Fax f, boolean delivered) {
		if (f.getReferralId() != null) {
			shares.lock(f.getReferralId());
		}
		Referral r = f.getReferralId() == null ? null : repository.lock(f.getReferralId(), f.getOrganizationId()).orElse(null);
		if (r == null) {
			plainFax(f, delivered);
			return;
		}
		String pages = f.getPages() == null ? "" : ", " + f.getPages() + (f.getPages() == 1 ? " page" : " pages");
		boolean latest = faxes.findFirstByReferralIdAndPurposeOrderByCreatedAtDesc(r.getId(), f.getPurpose())
				.map(x -> x.getId().equals(f.getId())).orElse(true);
		if ("REFERRAL".equals(f.getPurpose()) && latest && r.getStatus() == ReferralStatus.SENT && r.getSentHow() == null) {
			if (delivered) {
				referrals.move(null, r, ReferralStatus.DELIVERED, "FAX_REPORT", "Fax delivered" + pages, null);
			} else {
				referrals.move(null, r, ReferralStatus.FAX_FAILED, "FAX_REPORT", "Fax failed", f.getErrorText());
				failedTask(f, r);
			}
			return;
		}
		if ("REPORT".equals(f.getPurpose()) && latest && delivered && r.getStatus() == ReferralStatus.SEEN) {
			referrals.move(null, r, ReferralStatus.COMPLETED, "FAX_REPORT", "Report delivered and referral closed", null);
			tasks.completeReferralTasks(null, r.getPatientId(), r.getId());
			return;
		}
		// The referral already moved on, or this was a letter: keep the result in the history only
		referrals.logAs(null, ActivityType.SYSTEM, r, (f.getSubject() == null ? "Fax" : f.getSubject()) + (delivered ? ": fax delivered" : ": fax failed"),
				delivered ? null : f.getErrorText());
		if (!delivered) {
			failedTask(f, r);
		}
	}

	private void plainFax(Fax f, boolean delivered) {
		String to = f.getPartyName() == null ? f.getFaxNumber() : f.getPartyName();
		if (f.getPatientId() != null) {
			support.log(null, ActivityType.SYSTEM, f.getPatientId(), null, null, (delivered ? "Fax delivered to " : "Fax failed to ") + to,
					delivered ? f.getSubject() : f.getErrorText());
		}
		if (!delivered) {
			tasks.createSystemTask(null, f.getPatientId(), null, null, "Fax to " + to + " failed: send it again", "FOLLOW_UP",
					Priority.HIGH, Instant.now(), f.getSenderUserId());
		}
	}

	private void failedTask(Fax f, Referral r) {
		tasks.createSystemTask(null, r.getPatientId(), null, r.getId(),
				TaskService.REFERRAL_PREFIX + "fax to " + (f.getPartyName() == null ? f.getFaxNumber() : f.getPartyName()) + " failed, check the number",
				"FOLLOW_UP", Priority.HIGH, Instant.now(), r.getAssignedUserId());
	}
}
