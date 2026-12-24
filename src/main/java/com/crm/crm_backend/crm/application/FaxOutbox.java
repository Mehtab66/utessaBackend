package com.crm.crm_backend.crm.application;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.billing.application.EntitlementService;
import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.crm.application.RingCentralClient.FaxFile;
import com.crm.crm_backend.crm.application.RingCentralClient.RcApiException;
import com.crm.crm_backend.crm.domain.Fax;
import com.crm.crm_backend.crm.domain.RcConnection;
import com.crm.crm_backend.crm.infrastructure.FaxRepository;
import com.crm.crm_backend.crm.infrastructure.RcConnectionRepository;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Sends queued faxes through RingCentral and follows each one until RingCentral reports the result.
 *
 * <pre>QUEUED → SENDING → DELIVERED, or FAILED (after up to 3 tries for busy, no answer and similar)</pre>
 *
 * Every step is a short database update around the network call, never inside one transaction with it:
 * a fax that left the building can't be "rolled back". A fax is claimed with a conditional update, so
 * two runs (or two servers) never send the same one.
 */
@Component
public class FaxOutbox {

	private static final Logger log = LoggerFactory.getLogger(FaxOutbox.class);
	static final int MAX_TRIES = 3;
	private static final Duration WAIT_FOR_CONNECTION = Duration.ofHours(24);
	private static final Duration WAIT_FOR_REPORT = Duration.ofHours(6);
	/** Results worth another try: the line was the problem, not the number or our account. */
	private static final Set<String> TRY_AGAIN = Set.of("AllLinesInUse", "NoAnswer", "LineBusy", "CallerHungUp",
			"CallFailed", "TooManyCallsPerLine", "ReturnToDBQueue", "InternalError", "DBGeneralError", "NoFaxMachine", "Undefined");

	/** Told about every final result, inside the fax's practice. */
	public interface ResultListener {
		void faxFinished(Fax fax, boolean delivered);
	}

	private final JdbcTemplate jdbc;
	private final FaxRepository faxes;
	private final RcConnectionRepository connections;
	private final RingCentralConfig config;
	private final RingCentralTokens tokens;
	private final ReferralPdf pdf;
	private final PracticeLetterhead letterheads;
	private final ObjectProvider<ResultListener> listeners;
	private final EntitlementService entitlements;

	public FaxOutbox(JdbcTemplate jdbc, FaxRepository faxes, RcConnectionRepository connections, RingCentralConfig config,
			RingCentralTokens tokens, ReferralPdf pdf, PracticeLetterhead letterheads, ObjectProvider<ResultListener> listeners,
			EntitlementService entitlements) {
		this.entitlements = entitlements;
		this.jdbc = jdbc;
		this.faxes = faxes;
		this.connections = connections;
		this.config = config;
		this.tokens = tokens;
		this.pdf = pdf;
		this.letterheads = letterheads;
		this.listeners = listeners;
	}

	/** Can this practice send a fax right now? */
	public boolean canSend(UUID orgId) {
		return config.isConfigured() && connections.findByOrganizationId(orgId).stream().anyMatch(c -> "CONNECTED".equals(c.getStatus()));
	}

	/** Marks an outgoing fax ready to send. The caller saves it. */
	public static void queue(Fax f, UUID senderUserId) {
		f.setDirection("OUT");
		f.setStatus("QUEUED");
		f.setSenderUserId(senderUserId);
		f.setNextCheckAt(Instant.now());
	}

	/** One pass: send what is due and ask for the reports that are due. */
	public void tick() {
		List<UUID> due = jdbc.queryForList("SELECT id FROM crm_faxes WHERE direction = 'OUT' AND status IN ('QUEUED', 'SENDING') "
				+ "AND next_check_at <= NOW() ORDER BY next_check_at LIMIT 25", UUID.class);
		for (UUID id : due) {
			try {
				Fax f = faxes.findById(id).orElse(null);
				if (f == null) {
					continue;
				}
				if ("QUEUED".equals(f.getStatus())) {
					send(f);
				} else if ("SENDING".equals(f.getStatus())) {
					check(f);
				}
				JobRun.ok(1);
			} catch (RuntimeException ex) {
				JobRun.problem(null, ex);
				log.warn("Fax {} could not be handled: {}", id, ex.getMessage());
			}
		}
	}

	private void send(Fax f) {
		RcConnection sender = sender(f);
		// Without Patient Access the fax waits like one without a connection
		if (sender == null || !entitlements.works(f.getOrganizationId(), BillingModule.CRM)) {
			if (f.getCreatedAt().isBefore(Instant.now().minus(WAIT_FOR_CONNECTION))) {
				finish(f, "QUEUED", sender == null ? "Not sent: RingCentral was not connected for 24 hours."
						: "Not sent: Patient Access is not part of your plan.");
			} else {
				jdbc.update("UPDATE crm_faxes SET next_check_at = ? WHERE id = ? AND status = 'QUEUED'", in(60), f.getId());
			}
			return;
		}
		// Claim it. If the server stops before RingCentral answers, the check below finds it without an id.
		int claimed = jdbc.update("UPDATE crm_faxes SET status = 'SENDING', attempts = attempts + 1, external_id = NULL, sent_at = NOW(), "
				+ "connection_id = ?, next_check_at = ?, error_text = NULL, updated_at = NOW() WHERE id = ? AND status = 'QUEUED'",
				sender.getId(), in(600), f.getId());
		if (claimed != 1) {
			return;
		}
		f.setAttempts(f.getAttempts() + 1);
		String to = RingCentralService.toE164(f.getFaxNumber());
		if (to == null) {
			finish(f, "SENDING", "Not a valid US fax number.");
			return;
		}
		try {
			List<FaxFile> files = new ArrayList<>();
			if (f.isCoverPage()) {
				files.add(new FaxFile("cover.pdf", "application/pdf",
						pdf.cover(letterheads.of(f.getOrganizationId()), f.getPartyName(), f.getFaxNumber(), null, f.getPages(), f.getCoverNote())));
			}
			files.add(new FaxFile("document." + extension(f.getContentType()), f.getContentType(), f.getFileData()));
			JsonNode res = tokens.fax(sender.getId(), to, files);
			String id = res.path("id").asText("");
			if (id.isEmpty()) {
				finish(f, "SENDING", "RingCentral did not confirm this fax. Check with the office before sending again.");
				return;
			}
			jdbc.update("UPDATE crm_faxes SET external_id = ?, next_check_at = ?, updated_at = NOW() WHERE id = ?", id, in(20), f.getId());
		} catch (RcApiException ex) {
			log.warn("RingCentral refused fax {}: {} {}", f.getId(), ex.status(), ex.errorCode());
			boolean temporary = ex.status() == 0 || ex.status() == 429 || ex.status() >= 500;
			if (temporary) {
				retryOrFail(f, "RingCentral did not answer.");
			} else if (ex.status() == 403 || "InsufficientPermissions".equals(ex.errorCode()) || "CMN-401".equals(ex.errorCode())) {
				finish(f, "SENDING", "RingCentral does not allow faxes yet. Turn on the Faxes permission for the app, then connect RingCentral again.");
			} else {
				finish(f, "SENDING", "RingCentral refused this fax: " + ex.getMessage());
			}
		} catch (ApiException ex) {
			finish(f, "SENDING", ex.getMessage()); // the RingCentral sign-in expired
		}
	}

	private void check(Fax f) {
		if (f.getExternalId() == null) {
			finish(f, "SENDING", "We could not confirm that this fax was sent. Check with the office before sending it again.");
			return;
		}
		JsonNode m;
		try {
			m = tokens.call(f.getConnectionId(), "GET", "/restapi/v1.0/account/~/extension/~/message-store/" + f.getExternalId(), null);
		} catch (RcApiException | ApiException ex) {
			if (ex instanceof RcApiException rc && rc.status() == 404) {
				finish(f, "SENDING", "RingCentral has no delivery report for this fax. Check with the office.");
			} else {
				waitMore(f);
			}
			return;
		}
		JsonNode to = m.path("to").path(0);
		String status = to.path("messageStatus").asText(m.path("messageStatus").asText(""));
		switch (status) {
			// For a fax, "Sent" is RingCentral's final good result: the other machine took every page.
			case "Sent", "Delivered" -> finish(f, "SENDING", null);
			case "SendingFailed", "DeliveryFailed" -> {
				String code = to.path("faxErrorCode").asText("");
				if (TRY_AGAIN.contains(code) || code.isEmpty()) {
					retryOrFail(f, reason(code));
				} else {
					finish(f, "SENDING", reason(code));
				}
			}
			default -> waitMore(f);
		}
	}

	private void waitMore(Fax f) {
		if (f.getSentAt() != null && f.getSentAt().isBefore(Instant.now().minus(WAIT_FOR_REPORT))) {
			finish(f, "SENDING", "No delivery report after 6 hours. Check with the office before sending again.");
			return;
		}
		jdbc.update("UPDATE crm_faxes SET next_check_at = ? WHERE id = ? AND status = 'SENDING'", in(30), f.getId());
	}

	private void retryOrFail(Fax f, String why) {
		if (f.getAttempts() >= MAX_TRIES) {
			finish(f, "SENDING", why + " Tried " + f.getAttempts() + " times.");
			return;
		}
		jdbc.update("UPDATE crm_faxes SET status = 'QUEUED', external_id = NULL, next_check_at = ?, error_text = ?, updated_at = NOW() "
				+ "WHERE id = ? AND status = 'SENDING'", in(300L * f.getAttempts()), CrmSupport.truncate(why + " Trying again soon.", 255), f.getId());
	}

	/** Final result; {@code error} null means delivered. */
	private void finish(Fax f, String from, String error) {
		int done = jdbc.update("UPDATE crm_faxes SET status = ?, error_text = ?, finished_at = NOW(), next_check_at = NULL, updated_at = NOW() "
				+ "WHERE id = ? AND status = ?", error == null ? "DELIVERED" : "FAILED", CrmSupport.truncate(error, 255), f.getId(), from);
		if (done != 1) {
			return;
		}
		TenantContext.set(f.getOrganizationId(), null, null);
		try {
			Fax fresh = faxes.findById(f.getId()).orElse(f);
			listeners.orderedStream().forEach(l -> l.faxFinished(fresh, error == null));
		} finally {
			TenantContext.clear();
		}
	}

	/** The sender's own RingCentral when connected, else anyone's in the practice (same rule as texts). */
	private RcConnection sender(Fax f) {
		if (!config.isConfigured()) {
			return null;
		}
		List<RcConnection> all = connections.findByOrganizationId(f.getOrganizationId()).stream()
				.filter(c -> "CONNECTED".equals(c.getStatus())).toList();
		return all.stream().filter(c -> c.getUserId().equals(f.getSenderUserId())).findFirst().orElse(all.isEmpty() ? null : all.get(0));
	}

	private static String reason(String code) {
		return switch (code) {
			case "NoAnswer" -> "No answer.";
			case "LineBusy", "AllLinesInUse", "TooManyCallsPerLine" -> "The line was busy.";
			case "NoFaxMachine" -> "No fax machine answered.";
			case "CallerHungUp", "CallFailed", "CallDeclined", "NotAccepted" -> "The other side ended the call.";
			case "InvalidNumber", "WrongNumber", "UserNotFound", "UnknownCountryCode" -> "The fax number is not valid.";
			case "SentPartially" -> "Only some pages went through.";
			case "RenderingFailed", "ConvertError", "TooManyPages" -> "RingCentral could not read the document.";
			case "NoFaxSendPermission", "FaxSendingProhibited" -> "Your RingCentral user is not allowed to send faxes.";
			case "NotEnoughCredits", "AccountSuspended" -> "There is a problem with the RingCentral account.";
			default -> "The fax did not go through.";
		};
	}

	private static String extension(String type) {
		return switch (type == null ? "" : type.toLowerCase(Locale.ROOT)) {
			case "image/jpeg", "image/jpg" -> "jpg";
			case "image/png" -> "png";
			case "image/tiff" -> "tif";
			default -> "pdf";
		};
	}

	private static Timestamp in(long seconds) {
		return Timestamp.from(Instant.now().plusSeconds(seconds));
	}
}
