package com.crm.crm_backend.calendar.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Notices Zoom sends to the app's event endpoint. Only two are used:
 * <ul>
 * <li>{@code endpoint.url_validation}: Zoom checks the endpoint when it is saved, and every few days after.</li>
 * <li>{@code app_deauthorized}: the person removed the Utessa app in Zoom. Utessa deletes the stored Zoom tokens and
 * account details for that Zoom user at once (Zoom's rule for published apps).</li>
 * </ul>
 * Every notice must carry Zoom's signature ({@code x-zm-signature}: HMAC-SHA256 of {@code v0:timestamp:body} with the
 * app's secret token) and be no more than 5 minutes old.
 */
@Service
public class ZoomWebhookService {

	private static final Logger log = LoggerFactory.getLogger(ZoomWebhookService.class);
	static final long MAX_AGE_SECONDS = 300;

	private final ZoomConfig config;
	private final CalConnectionRepository connections;
	private final CalendarAudit audit;
	private final ObjectMapper json = new ObjectMapper();

	public ZoomWebhookService(ZoomConfig config, CalConnectionRepository connections, CalendarAudit audit) {
		this.config = config;
		this.connections = connections;
		this.audit = audit;
	}

	/** What to answer Zoom: an HTTP status and an optional JSON body. */
	public record Reply(int status, Map<String, String> body) {
	}

	@Transactional
	public Reply handle(String body, String signature, String timestamp) {
		String secret = config.webhookSecret();
		if (secret.isEmpty()) {
			// Not set up: refuse everything (nothing can be checked).
			return new Reply(404, null);
		}
		if (!validSignature(secret, body, signature, timestamp)) {
			log.warn("Zoom notice refused: bad or old signature.");
			return new Reply(401, null);
		}
		JsonNode n;
		try {
			n = json.readTree(body == null ? "" : body);
		} catch (Exception ex) {
			return new Reply(400, null);
		}
		String event = n.path("event").asText("");
		JsonNode payload = n.path("payload");
		if ("endpoint.url_validation".equals(event)) {
			String plain = payload.path("plainToken").asText("");
			if (plain.isEmpty()) {
				return new Reply(400, null);
			}
			return new Reply(200, Map.of("plainToken", plain, "encryptedToken", hmacHex(secret, plain)));
		}
		if ("app_deauthorized".equals(event)) {
			String clientId = payload.path("client_id").asText("");
			if (!clientId.isEmpty() && !clientId.equals(config.clientId())) {
				// Meant for another Zoom app with the same secret: ignore.
				return new Reply(200, null);
			}
			removed(payload.path("user_id").asText(""), payload.path("account_id").asText(""));
			return new Reply(200, null);
		}
		// Other notices are not used; answer OK so Zoom doesn't retry.
		return new Reply(200, null);
	}

	/** Deletes the tokens and account details Utessa holds for this Zoom user (in every practice). */
	void removed(String zoomUserId, String zoomAccountId) {
		if (zoomUserId.isBlank()) {
			return;
		}
		List<CalConnection> found = connections.findByProviderAndAccountSubject(CalConnection.PROVIDER_ZOOM, zoomUserId);
		for (CalConnection c : found) {
			if (!zoomAccountId.isBlank() && c.getHostedDomain() != null && !zoomAccountId.equals(c.getHostedDomain())) {
				continue;
			}
			TenantContext.set(c.getOrganizationId(), c.getUserId(), "OWNER");
			try {
				// No revoke call: Zoom has already ended the grant.
				connections.delete(c);
				audit.record(c.getOrganizationId(), c.getUserId(), c.getUserId(), CalendarAudit.ZOOM_REMOVED_IN_ZOOM,
						"Zoom app removed in Zoom; Utessa deleted the Zoom tokens and account details");
			} finally {
				TenantContext.clear();
			}
		}
		log.info("Zoom app removed by a Zoom user; {} connection(s) deleted.", found.size());
	}

	static boolean validSignature(String secret, String body, String signature, String timestamp) {
		if (signature == null || timestamp == null || !signature.startsWith("v0=")) {
			return false;
		}
		long ts;
		try {
			ts = Long.parseLong(timestamp.trim());
		} catch (NumberFormatException ex) {
			return false;
		}
		// Zoom sends seconds; accept milliseconds too.
		long seconds = ts > 100_000_000_000L ? ts / 1000 : ts;
		if (Math.abs(Instant.now().getEpochSecond() - seconds) > MAX_AGE_SECONDS) {
			return false;
		}
		String expected = "v0=" + hmacHex(secret, "v0:" + timestamp.trim() + ":" + (body == null ? "" : body));
		return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), signature.getBytes(StandardCharsets.UTF_8));
	}

	static String hmacHex(String secret, String text) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
			return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
		} catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}
}
