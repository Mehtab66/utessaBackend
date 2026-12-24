package com.crm.crm_backend.crm.application;

import java.io.IOException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.billing.application.EntitlementService;
import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.FaxReading;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;
import com.crm.crm_backend.shared.security.FileCipher;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.crm.crm_backend.tools.application.AiJobs;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * When the AI could not read a fax that somebody asked it to read, Utessa tries again up to 3 times. The reading waits
 * on the fax for a person to check; it never fills in or changes a record.
 */
@Component
public class FaxAiRetry {

	private static final Logger log = LoggerFactory.getLogger(FaxAiRetry.class);
	private static final int MAX_TRIES = 3;
	private static final int WAIT_SECONDS = 600;

	private final JdbcTemplate jdbc;
	private final FaxReader reader;
	private final ReferralPdf pdf;
	private final FileCipher cipher;
	private final ObjectMapper json;
	private final AiJobs ai;
	private final EntitlementService entitlements;

	public FaxAiRetry(JdbcTemplate jdbc, FaxReader reader, ReferralPdf pdf, FileCipher cipher, ObjectMapper json, AiJobs ai, EntitlementService entitlements) {
		this.jdbc = jdbc;
		this.reader = reader;
		this.pdf = pdf;
		this.cipher = cipher;
		this.json = json;
		this.ai = ai;
		this.entitlements = entitlements;
	}

	/** Plans the tries. False when the fax was sorted meanwhile. */
	boolean later(UUID org, UUID fax) {
		return jdbc.update("UPDATE crm_faxes SET ai_status = 'WAITING', ai_tries = 0, ai_next_try_at = ?, ai_reading = NULL WHERE id = ? AND organization_id = ? AND status = 'RECEIVED'",
				Timestamp.from(Instant.now().plusSeconds(WAIT_SECONDS)), fax, org) == 1;
	}

	/** Somebody got the answer now. */
	void forget(UUID org, UUID fax) {
		jdbc.update("UPDATE crm_faxes SET ai_status = NULL, ai_next_try_at = NULL, ai_reading = NULL WHERE id = ? AND organization_id = ? AND ai_status IS NOT NULL", fax, org);
	}

	Optional<FaxReading> reading(UUID org, UUID fax) {
		return jdbc.query("SELECT ai_reading FROM crm_faxes WHERE id = ? AND organization_id = ? AND status = 'RECEIVED' AND ai_status = 'READ'", (rs, i) -> {
			try {
				return json.readValue(cipher.decrypt(rs.getBytes(1)), FaxReading.class);
			} catch (IOException ex) {
				throw new IllegalStateException("A saved fax reading can't be opened", ex);
			}
		}, fax, org).stream().findFirst();
	}

	@ScheduledJob(key = "fax-ai-retry", name = "Read a fax with AI again", group = "Patient Access", every = "600000",
			about = "When AI could not read a fax, tries up to 3 more times. Then the fax asks staff to read it themselves.")
	public void scheduled() {
		run(Instant.now());
	}

	public void run(Instant now) {
		// A sorted fax does not need its reading any more
		jdbc.update("UPDATE crm_faxes SET ai_status = NULL, ai_next_try_at = NULL, ai_reading = NULL WHERE ai_status IS NOT NULL AND status <> 'RECEIVED'");
		record Row(UUID id, UUID org) {
		}
		List<Row> due = jdbc.query("SELECT id, organization_id FROM crm_faxes WHERE ai_status = 'WAITING' AND ai_next_try_at <= ? ORDER BY ai_next_try_at LIMIT 100",
				(rs, i) -> new Row(rs.getObject("id", UUID.class), rs.getObject("organization_id", UUID.class)), Timestamp.from(now));
		for (Row row : due) {
			TenantContext.set(row.org(), null, null);
			try {
				again(row.org(), row.id(), now);
			} catch (RuntimeException ex) {
				JobRun.problem(row.org(), ex);
				log.warn("AI could not read fax {} again: {}", row.id(), ex.getClass().getSimpleName());
			} finally {
				TenantContext.clear();
			}
		}
	}

	private void again(UUID org, UUID fax, Instant now) {
		if (!entitlements.works(org, BillingModule.CRM) || jdbc.update(
				"UPDATE crm_faxes SET ai_status = 'FAILED', ai_next_try_at = NULL WHERE id = ? AND (ai_tries >= ? OR file_data IS NULL)", fax, MAX_TRIES) == 1) {
			return;
		}
		// Without AI, or with the month used up, the fax waits and no try is lost
		if (!ai.take(org)) {
			return;
		}
		// Saved before it starts, so a crash never tries forever
		int tries = jdbc.queryForObject("UPDATE crm_faxes SET ai_tries = ai_tries + 1, ai_next_try_at = ? WHERE id = ? RETURNING ai_tries", Integer.class,
				Timestamp.from(now.plusSeconds(WAIT_SECONDS)), fax);
		try {
			byte[] pages = jdbc.queryForObject("SELECT file_data, content_type FROM crm_faxes WHERE id = ?",
					(rs, i) -> pdf.toPdf(cipher.decrypt(rs.getBytes(1)), rs.getString(2)), fax);
			FaxReading read = reader.read(org, pages, pdf.pages(pages));
			if (jdbc.update("UPDATE crm_faxes SET ai_status = 'READ', ai_next_try_at = NULL, ai_reading = ? WHERE id = ? AND status = 'RECEIVED' AND ai_status = 'WAITING'",
					cipher.encrypt(json.writeValueAsBytes(read)), fax) == 1) {
				JobRun.ok(1);
			}
		} catch (IOException | RuntimeException ex) {
			if (tries >= MAX_TRIES) {
				jdbc.update("UPDATE crm_faxes SET ai_status = 'FAILED', ai_next_try_at = NULL WHERE id = ? AND ai_status = 'WAITING'", fax);
			}
			JobRun.problem(org, ex);
			log.warn("AI could not read fax {} (try {}): {}", fax, tries, ex.getClass().getSimpleName());
		}
	}
}
