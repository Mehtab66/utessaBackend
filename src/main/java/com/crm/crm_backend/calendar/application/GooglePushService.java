package com.crm.crm_backend.calendar.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.crm.crm_backend.calendar.application.GoogleClient.GoogleApiException;
import com.crm.crm_backend.calendar.domain.CalCalendar;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.infrastructure.CalCalendarRepository;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Google push notifications (Calendar API {@code events.watch}). One channel per shown calendar that Utessa can read.
 * A notice only says "this calendar changed": it is accepted when the channel exists and its secret token matches
 * the stored hash, is handled once per (channel, message number), and only marks the calendar for a quick sync.
 * Nothing else from the request is used. Without a public HTTPS address ({@code google.webhook-base-url}) no
 * channels are opened and the regular poll does all the work.
 */
@Service
public class GooglePushService {

	private static final Logger log = LoggerFactory.getLogger(GooglePushService.class);

	/** Channels are replaced this long before they expire. */
	static final Duration RENEW_BEFORE = Duration.ofDays(1);
	/** What Utessa asks for; Google may give less. */
	static final Duration CHANNEL_TTL = Duration.ofDays(7);
	/** Wait after a failed try to open a channel. */
	static final Duration RETRY_AFTER = Duration.ofHours(1);

	public enum Result {
		/** Accepted; the calendar will sync. */
		ACCEPTED,
		/** The first "sync" notice of a new channel, or a repeat: nothing to do. */
		NOTHING_TO_DO,
		/** Unknown or closed channel: ignored. */
		IGNORED,
		/** The channel token or resource id does not match: refused. */
		FORBIDDEN
	}

	private final GoogleConfig config;
	private final GoogleTokens tokens;
	private final CalCalendarRepository calendars;
	private final CalConnectionRepository connections;
	private final JdbcTemplate jdbc;
	private final ObjectMapper json;
	private final SecureRandom random = new SecureRandom();

	public GooglePushService(GoogleConfig config, GoogleTokens tokens, CalCalendarRepository calendars,
			CalConnectionRepository connections, JdbcTemplate jdbc, ObjectMapper json) {
		this.config = config;
		this.tokens = tokens;
		this.calendars = calendars;
		this.connections = connections;
		this.jdbc = jdbc;
		this.json = json;
	}

	// ── notices from Google ──────────────────────────────────────────────

	public Result receive(String channelId, String channelToken, String resourceId, String state, String messageNumber) {
		if (blank(channelId) || blank(state)) {
			return Result.IGNORED;
		}
		CalCalendar cal = calendars.findByPushChannelId(channelId).orElse(null);
		if (cal == null || cal.getPushTokenHash() == null) {
			return Result.IGNORED;
		}
		if (blank(channelToken) || !MessageDigest.isEqual(
				hash(channelToken).getBytes(StandardCharsets.US_ASCII), cal.getPushTokenHash().getBytes(StandardCharsets.US_ASCII))) {
			log.warn("Google push notice refused: wrong channel token for channel {}", channelId);
			return Result.FORBIDDEN;
		}
		if (cal.getPushResourceId() != null && resourceId != null && !cal.getPushResourceId().equals(resourceId)) {
			log.warn("Google push notice refused: wrong resource for channel {}", channelId);
			return Result.FORBIDDEN;
		}
		long number;
		try {
			number = Long.parseLong(messageNumber == null ? "" : messageNumber.trim());
		} catch (NumberFormatException ex) {
			return Result.IGNORED;
		}
		String cleanState = state.length() > 20 ? state.substring(0, 20) : state;
		int inserted = jdbc.update("""
				insert into cal_push_notifications (id, organization_id, calendar_id, channel_id, message_number, resource_state)
				values (?, ?, ?, ?, ?, ?) on conflict (channel_id, message_number) do nothing""",
				UUID.randomUUID(), cal.getOrganizationId(), cal.getId(), channelId, number, cleanState);
		if (inserted == 0 || "sync".equals(cleanState)) {
			return Result.NOTHING_TO_DO;
		}
		calendars.requestSync(cal.getId(), Instant.now());
		return Result.ACCEPTED;
	}

	// ── opening, renewing and stopping channels ──────────────────────────

	/** Opens or renews the channel of every shown calendar that needs it. Returns how many were opened. */
	public int renewDue(Instant now) {
		int opened = 0;
		if (!config.pushEnabled()) {
			// The address was removed: close channels that are still open, so Google stops sending.
			for (CalCalendar cal : calendars.findWithPush()) {
				stop(cal);
			}
			return 0;
		}
		for (CalConnection c : connections.findByProviderAndStatus(CalConnection.PROVIDER_GOOGLE, CalConnection.CONNECTED)) {
			for (CalCalendar cal : calendars.findByConnectionIdAndShownTrue(c.getId())) {
				if (needsChannel(cal, now) && open(cal, now)) {
					opened++;
				}
			}
		}
		return opened;
	}

	boolean needsChannel(CalCalendar cal, Instant now) {
		if (!cal.isShown() || !cal.canReadEvents()) {
			return false;
		}
		if (cal.getPushRetryAt() != null && cal.getPushRetryAt().isAfter(now)) {
			return false;
		}
		return !cal.hasLivePush(now) || cal.getPushExpiresAt().isBefore(now.plus(RENEW_BEFORE));
	}

	/** Opens a new channel; the old one (if any) is stopped only after the new one works. */
	boolean open(CalCalendar cal, Instant now) {
		String channelId = UUID.randomUUID().toString();
		byte[] secret = new byte[32];
		random.nextBytes(secret);
		String token = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
		ObjectNode body = json.createObjectNode();
		body.put("id", channelId);
		body.put("type", "web_hook");
		body.put("address", config.pushAddress());
		body.put("token", token);
		body.putObject("params").put("ttl", String.valueOf(CHANNEL_TTL.toSeconds()));
		JsonNode res;
		try {
			res = tokens.calendarSend(cal.getConnectionId(), "POST",
					"/calendars/" + GoogleSyncService.pathSegment(cal.getProviderCalendarId()) + "/events/watch", body, null);
		} catch (RuntimeException ex) {
			// One account's problem (a refused address, a revoked grant) never stops the others.
			String message = ex instanceof GoogleApiException || ex instanceof ApiException
					? (ex.getMessage() == null ? "Google refused live updates." : ex.getMessage())
					: "Google could not be reached.";
			calendars.pushFailed(cal.getId(), now.plus(RETRY_AFTER), cut("Live updates not available: " + message, 500));
			log.info("Google push channel could not be opened for calendar {}: {}", cal.getId(), message);
			return false;
		}
		Instant expires = now.plus(CHANNEL_TTL);
		String expiration = res.path("expiration").asText("");
		if (!expiration.isBlank()) {
			try {
				expires = Instant.ofEpochMilli(Long.parseLong(expiration));
			} catch (NumberFormatException ignored) {
				// keep the requested TTL
			}
		}
		String oldChannel = cal.getPushChannelId();
		String oldResource = cal.getPushResourceId();
		calendars.savePush(cal.getId(), channelId, res.path("resourceId").asText(null), hash(token), expires);
		if (oldChannel != null) {
			stopAtGoogle(cal.getConnectionId(), oldChannel, oldResource);
		}
		return true;
	}

	/** Stops the calendar's channel at Google (best effort) and forgets it. Call before the tokens are revoked. */
	public void stop(CalCalendar cal) {
		if (cal.getPushChannelId() == null) {
			return;
		}
		stopAtGoogle(cal.getConnectionId(), cal.getPushChannelId(), cal.getPushResourceId());
		calendars.clearPush(cal.getId(), cal.getPushChannelId());
		cal.clearPush();
	}

	/** Stops every channel of a connection (disconnect, or a different Google account). */
	public void stopAll(UUID connectionId) {
		List<CalCalendar> list = calendars.findByConnectionIdOrderByPrimaryDescNameAsc(connectionId);
		for (CalCalendar cal : list) {
			stop(cal);
		}
	}

	private void stopAtGoogle(UUID connectionId, String channelId, String resourceId) {
		if (resourceId == null) {
			return;
		}
		try {
			ObjectNode body = json.createObjectNode().put("id", channelId).put("resourceId", resourceId);
			tokens.calendarSend(connectionId, "POST", "/channels/stop", body, null);
		} catch (RuntimeException ex) {
			// The channel ends by itself when it expires; notices for it are ignored.
			log.debug("Google push channel {} could not be stopped: {}", channelId, ex.getMessage());
		}
	}

	static String hash(String value) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static boolean blank(String v) {
		return v == null || v.isBlank();
	}

	private static String cut(String v, int max) {
		return v.length() > max ? v.substring(0, max) : v;
	}
}
