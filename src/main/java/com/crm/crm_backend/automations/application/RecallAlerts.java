package com.crm.crm_backend.automations.application;

import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.automations.application.AutomationStore.Person;
import com.crm.crm_backend.automations.application.AutomationStore.Practice;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;

/** Tells the front desk how many patients to call back today. */
@Component
public class RecallAlerts {

	private final AutomationStore store;
	private final AutomationMessages messages;
	private final JdbcTemplate jdbc;

	public RecallAlerts(AutomationStore store, AutomationMessages messages, JdbcTemplate jdbc) {
		this.store = store;
		this.messages = messages;
		this.jdbc = jdbc;
	}

	@ScheduledJob(key = "recalls", name = "Recall list for the front desk", group = "Patient Access", every = "600000",
			about = "On weekdays at 8:00 in each practice's time: shows how many patients to call back.")
	public void run() {
		run(Instant.now());
	}

	void run(Instant now) {
		store.daily(Automation.RECALLS, 8, true, now, (practice, today) -> tell(practice, today, now));
	}

	private void tell(Practice practice, LocalDate today, Instant now) {
		UUID org = practice.id();
		// A patient who booked again needs no call, even when the list was not updated.
		int[] n = jdbc.queryForObject("""
				SELECT COUNT(DISTINCT r.patient_id), COUNT(DISTINCT r.patient_id) FILTER (WHERE r.next_attempt_on < ?)
				FROM crm_recalls r
				WHERE r.organization_id = ? AND r.status IN ('TO_CALL', 'NOT_REACHED') AND (r.next_attempt_on IS NULL OR r.next_attempt_on <= ?)
				  AND NOT EXISTS (SELECT 1 FROM crm_appointments a WHERE a.organization_id = r.organization_id AND a.patient_id = r.patient_id
				    AND a.status IN ('SCHEDULED', 'CONFIRMED') AND a.starts_at > ?)
				""", (rs, i) -> new int[] { rs.getInt(1), rs.getInt(2) }, Date.valueOf(today), org, Date.valueOf(today), java.sql.Timestamp.from(now));
		if (n[0] == 0) {
			return;
		}
		String title = n[0] == 1 ? "1 patient to call back today" : n[0] + " patients to call back today";
		String body = (n[1] == 0 ? "" : n[1] == 1 ? "1 is waiting since yesterday or earlier. " : n[1] + " are waiting since yesterday or earlier. ")
				+ "Open the recall list to start.";
		for (Person to : store.recipients(org, Automation.RECALLS)) {
			messages.alert(org, Automation.RECALLS, to.userId(), title, body, "/app/crm/recalls", false, true);
			JobRun.ok(1);
		}
	}
}
