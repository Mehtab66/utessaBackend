package com.crm.crm_backend.crm.application;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.billing.application.EntitlementService;
import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.crm.application.RingCentralClient.RcApiException;
import com.crm.crm_backend.crm.domain.Fax;
import com.crm.crm_backend.crm.infrastructure.FaxRepository;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Brings faxes from RingCentral into the fax inbox.
 *
 * Each pass asks for everything since the last good pass plus one day of overlap, and skips what is already
 * saved. The "last good" time only moves when every fax of the pass was saved, so a fax is never missed
 * because of a short outage. A fax that can't be read is still listed, with the reason.
 */
@Component
public class FaxReceiver {

	private static final Logger log = LoggerFactory.getLogger(FaxReceiver.class);
	/** How far back the first connection goes, and the oldest fax ever asked for. */
	private static final Duration HISTORY = Duration.ofDays(30);
	private static final Duration OVERLAP = Duration.ofDays(1);
	private static final Duration WAIT_AFTER_ERROR = Duration.ofMinutes(10);
	private static final int PER_PAGE = 100;
	/** Keeps one pass inside RingCentral's request limits; the rest comes with the next pass. */
	private static final int MAX_DOWNLOADS = 25;
	private static final int MAX_BYTES = 25 * 1024 * 1024;

	private record Line(UUID id, UUID orgId, Instant lastSync) {
	}

	private final JdbcTemplate jdbc;
	private final FaxRepository faxes;
	private final RingCentralConfig config;
	private final RingCentralTokens tokens;
	private final ReferralPdf pdf;

	private final FileGuard guard;
	private final EntitlementService entitlements;

	public FaxReceiver(JdbcTemplate jdbc, FaxRepository faxes, RingCentralConfig config, RingCentralTokens tokens, ReferralPdf pdf, FileGuard guard,
			EntitlementService entitlements) {
		this.entitlements = entitlements;
		this.guard = guard;
		this.jdbc = jdbc;
		this.faxes = faxes;
		this.config = config;
		this.tokens = tokens;
		this.pdf = pdf;
	}

	public void tick() {
		if (!config.isConfigured()) {
			return;
		}
		List<Line> lines = jdbc.query("SELECT id, organization_id, last_fax_sync_at FROM crm_rc_connections WHERE status = 'CONNECTED' "
				+ "AND (fax_sync_error IS NULL OR fax_checked_at < ?)",
				(rs, i) -> new Line(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
						rs.getTimestamp(3) == null ? null : rs.getTimestamp(3).toInstant()), Timestamp.from(Instant.now().minus(WAIT_AFTER_ERROR)));
		for (Line line : lines) {
			if (!entitlements.works(line.orgId(), BillingModule.CRM)) {
				continue;
			}
			Instant start = Instant.now();
			try {
				boolean all = receive(line, start);
				JobRun.ok(1);
				jdbc.update("UPDATE crm_rc_connections SET fax_checked_at = ?, fax_sync_error = NULL WHERE id = ?", Timestamp.from(start), line.id());
				if (all) {
					jdbc.update("UPDATE crm_rc_connections SET last_fax_sync_at = ? WHERE id = ?", Timestamp.from(start), line.id());
				}
			} catch (RcApiException ex) {
				if (ex.status() == 429) {
					continue; // too many requests: what is left comes with the next pass
				}
				JobRun.problem(line.orgId(), ex);
				log.warn("Faxes of connection {} could not be received: {} {}", line.id(), ex.status(), ex.errorCode());
				failed(line, start, ex.status() == 401 || ex.status() == 403
						? "RingCentral does not let Utessa receive faxes yet. Turn on the Faxes permission for the app, then connect RingCentral again."
						: "RingCentral did not answer. Utessa tries again every 10 minutes.");
			} catch (ApiException ex) {
				JobRun.problem(line.orgId(), ex);
				failed(line, start, ex.getMessage()); // the sign-in expired
			} catch (RuntimeException ex) {
				JobRun.problem(line.orgId(), ex);
				log.warn("Faxes of connection {} could not be saved", line.id(), ex);
				failed(line, start, "Some faxes could not be saved. Utessa tries again every 10 minutes.");
			}
		}
	}

	private void failed(Line line, Instant at, String message) {
		jdbc.update("UPDATE crm_rc_connections SET fax_checked_at = ?, fax_sync_error = ? WHERE id = ?", Timestamp.from(at),
				CrmSupport.truncate(message, 255), line.id());
	}

	/** True when every fax up to now is saved. */
	private boolean receive(Line line, Instant now) {
		Instant oldest = now.minus(HISTORY);
		Instant from = line.lastSync() == null || line.lastSync().minus(OVERLAP).isBefore(oldest) ? oldest : line.lastSync().minus(OVERLAP);
		int downloads = 0;
		for (int page = 1;; page++) {
			JsonNode res = tokens.call(line.id(), "GET", "/restapi/v1.0/account/~/extension/~/message-store?messageType=Fax&direction=Inbound"
					+ "&availability=Alive&perPage=" + PER_PAGE + "&page=" + page + "&dateFrom=" + RingCentralClient.enc(from.toString()), null);
			JsonNode records = res.path("records");
			for (JsonNode m : records) {
				String id = m.path("id").asText("");
				if (id.isEmpty() || !"Received".equals(m.path("messageStatus").asText("Received"))
						|| faxes.existsByOrganizationIdAndDirectionAndExternalId(line.orgId(), "IN", id)) {
					continue;
				}
				if (++downloads > MAX_DOWNLOADS) {
					return false;
				}
				save(line, id, m);
			}
			if (records.isEmpty() || res.path("navigation").path("nextPage").path("uri").asText("").isEmpty()) {
				return true;
			}
		}
	}

	private void save(Line line, String id, JsonNode m) {
		Fax f = new Fax();
		f.setOrganizationId(line.orgId());
		f.setDirection("IN");
		f.setStatus("RECEIVED");
		f.setConnectionId(line.id());
		f.setExternalId(id);
		f.setFaxNumber(CrmSupport.truncate(CrmSupport.clean(m.path("from").path("phoneNumber").asText(null)), 50));
		f.setPartyName(CrmSupport.truncate(CrmSupport.clean(m.path("from").path("name").asText(null)), 150));
		f.setReceivedAt(time(m.path("creationTime").asText(null)));
		f.setPages(m.path("faxPageCount").isInt() ? m.path("faxPageCount").asInt() : null);
		f.setCreatedByName("RingCentral");
		f.setErrorText(document(line, f, m));
		TenantContext.set(line.orgId(), null, null);
		try {
			faxes.saveAndFlush(f);
		} catch (DataIntegrityViolationException ex) {
			if (!faxes.existsByOrganizationIdAndDirectionAndExternalId(line.orgId(), "IN", id)) {
				throw ex;
			}
			// Another server saved it a moment ago
		} finally {
			TenantContext.clear();
		}
	}

	/** Adds the pages. Returns what is wrong when they can't be read; a short outage is thrown, so the fax is tried again. */
	private String document(Line line, Fax f, JsonNode m) {
		String uri = null;
		for (JsonNode a : m.path("attachments")) {
			if (uri == null || "RenderedDocument".equals(a.path("type").asText())) {
				uri = a.path("uri").asText(null);
			}
		}
		if (uri == null) {
			return "RingCentral has no document for this fax. Open it in RingCentral.";
		}
		byte[] data;
		try {
			data = tokens.download(line.id(), uri, MAX_BYTES);
		} catch (RcApiException ex) {
			return switch (ex.status()) {
				case 400, 404, 410 -> "RingCentral could not give this document. Open it in RingCentral.";
				case 413 -> "This fax is larger than 25 MB. Open it in RingCentral.";
				default -> throw ex;
			};
		}
		String type = ReferralPdf.typeOf(data);
		if (type == null) {
			return "This fax is in a format Utessa can't show. Open it in RingCentral.";
		}
		try {
			guard.scan(data);
		} catch (ApiException ex) {
			if (ex.getStatus() != org.springframework.http.HttpStatus.BAD_REQUEST) {
				throw ex; // the scanner is down: tried again with the next pass
			}
			return "The virus check stopped this fax, so its pages were not saved. Call the sender.";
		}
		String problem = null;
		try {
			f.setPages(pdf.pages(pdf.toPdf(data, type)));
		} catch (RuntimeException ex) {
			problem = "Utessa could not read every page of this fax. Check that it opens.";
		}
		f.setContentType(type);
		f.setFileData(data);
		f.setFileSize(data.length);
		f.setFileName("fax-" + f.getReceivedAt().toString().substring(0, 10) + switch (type) {
			case "image/tiff" -> ".tif";
			case "image/png" -> ".png";
			case "image/jpeg" -> ".jpg";
			default -> ".pdf";
		});
		return problem;
	}

	private static Instant time(String s) {
		try {
			return s == null ? Instant.now() : OffsetDateTime.parse(s).toInstant();
		} catch (RuntimeException ex) {
			return Instant.now();
		}
	}
}
