package com.crm.crm_backend.calendar.application;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.calendar.api.CalendarDtos.AuthorizeResponse;
import com.crm.crm_backend.calendar.api.CalendarDtos.EventDetail;
import com.crm.crm_backend.calendar.api.CalendarDtos.MeetingRequest;
import com.crm.crm_backend.calendar.api.CalendarDtos.ZoomStatus;
import com.crm.crm_backend.calendar.application.GoogleCalendarService.CallbackResult;
import com.crm.crm_backend.calendar.application.ZoomClient.ZoomApiException;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.domain.CalEvent;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.calendar.infrastructure.CalEventRepository;
import com.crm.crm_backend.crm.application.TokenCipher;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.annotation.PostConstruct;

/**
 * Zoom video links (phase 8). Zoom is not a calendar: each person connects their own Zoom account, and a meeting
 * saved to their Google or Outlook calendar can carry a Zoom link instead of Google Meet or Teams. Utessa makes the
 * Zoom meeting, adds the join link to the invite details, and keeps the Zoom meeting in step when the meeting is
 * moved or cancelled. Patient meetings and AI notes are not offered with Zoom (no BAA path set up for Zoom here).
 */
@Service
public class ZoomService {

	private static final Logger log = LoggerFactory.getLogger(ZoomService.class);
	private static final SecureRandom RANDOM = new SecureRandom();
	private static final long STATE_TTL_SECONDS = 600;
	private static final DateTimeFormatter ZOOM_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
	static final String ZOOM = CalConnection.PROVIDER_ZOOM;

	private final ZoomConfig config;
	private final ZoomClient client;
	private final ZoomTokens tokens;
	private final TokenCipher cipher;
	private final CalConnectionRepository connections;
	private final CalEventRepository events;
	private final MembershipRepository memberships;
	private final CalendarSettingsService settings;
	private final CalendarAudit audit;
	private final ObjectMapper json = new ObjectMapper();

	public ZoomService(ZoomConfig config, ZoomClient client, ZoomTokens tokens, TokenCipher cipher,
			CalConnectionRepository connections, CalEventRepository events, MembershipRepository memberships,
			CalendarSettingsService settings, CalendarAudit audit) {
		this.config = config;
		this.client = client;
		this.tokens = tokens;
		this.cipher = cipher;
		this.connections = connections;
		this.events = events;
		this.memberships = memberships;
		this.settings = settings;
		this.audit = audit;
	}

	/** Lets the practice settings remove Zoom connections (turning Zoom off, a member leaving). */
	@PostConstruct
	void register() {
		settings.setZoomDisconnect(tokens::revokeAndDelete);
	}

	/* ── Status and connect ─────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public ZoomStatus status(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = mine(p);
		return new ZoomStatus(config.isConfigured(), settings.zoomEnabled(p.organizationId()), c != null && c.isConnected(),
				c == null ? "NOT_CONNECTED" : c.getStatus(), c == null ? null : c.getAccountEmail(),
				c == null ? null : c.getAccountName(), c == null ? null : c.getConnectedAt(),
				c == null || c.isConnected() ? null : c.getLastError(),
				RoleGuard.has(p, "settings") ? config.redirectUri() : null);
	}

	public AuthorizeResponse authorizeUrl(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		requireReady(p.organizationId());
		byte[] nonce = new byte[12];
		RANDOM.nextBytes(nonce);
		String state = cipher.sign(String.join("|", "zoom", p.organizationId().toString(), p.userId().toString(),
				String.valueOf(Instant.now().getEpochSecond() + STATE_TTL_SECONDS), HexFormat.of().formatHex(nonce)));
		return new AuthorizeResponse(client.authorizeUrl(state));
	}

	/** Handles Zoom's redirect. Runs without a Utessa session: identity comes only from the signed state. */
	@Transactional
	public CallbackResult handleCallback(String code, String state, String error) {
		if (error != null && !error.isBlank()) {
			return new CallbackResult(false, "access_denied".equals(error)
					? "Zoom was not connected because the sign-in was cancelled." : "Zoom sign-in failed: " + error);
		}
		String payload = cipher.verify(state);
		String bad = "The Zoom sign-in link was not valid. Start again from Utessa.";
		if (payload == null || code == null || code.isBlank()) {
			return new CallbackResult(false, bad);
		}
		String[] parts = payload.split("\\|");
		UUID orgId;
		UUID userId;
		try {
			if (parts.length < 5 || !"zoom".equals(parts[0])) {
				return new CallbackResult(false, bad);
			}
			if (Long.parseLong(parts[3]) < Instant.now().getEpochSecond()) {
				return new CallbackResult(false, "The Zoom sign-in took too long. Start again from Utessa.");
			}
			orgId = UUID.fromString(parts[1]);
			userId = UUID.fromString(parts[2]);
		} catch (IllegalArgumentException ex) {
			return new CallbackResult(false, bad);
		}
		var membership = memberships.findByUserIdAndOrganizationId(userId, orgId).orElse(null);
		if (membership == null) {
			return new CallbackResult(false, "Your Utessa account is no longer a member of this practice.");
		}
		if (!config.isConfigured() || !settings.zoomEnabled(orgId)) {
			return new CallbackResult(false, "Your practice has turned off Zoom.");
		}
		UUID prevOrg = TenantContext.getOrganizationId();
		UUID prevUser = TenantContext.getUserId();
		String prevRole = TenantContext.getRole();
		TenantContext.set(orgId, userId, membership.getRole().name());
		try {
			return connect(orgId, userId, code);
		} finally {
			if (prevOrg == null) {
				TenantContext.clear();
			} else {
				TenantContext.set(prevOrg, prevUser, prevRole);
			}
		}
	}

	private CallbackResult connect(UUID orgId, UUID userId, String code) {
		JsonNode token;
		JsonNode me;
		try {
			token = client.exchangeCode(code);
			if (token.path("refresh_token").asText("").isBlank()) {
				return new CallbackResult(false, "Zoom did not give Utessa lasting access. Connect again.");
			}
			me = client.api(token.path("access_token").asText(), "GET", "/users/me", null);
		} catch (ZoomApiException ex) {
			log.warn("Zoom sign-in failed: {}", ex.getMessage());
			return new CallbackResult(false, "Zoom sign-in failed: " + ex.getMessage());
		}
		CalConnection c = connections.findByOrganizationIdAndUserIdAndProvider(orgId, userId, ZOOM).orElseGet(() -> {
			CalConnection n = new CalConnection();
			n.setOrganizationId(orgId);
			n.setUserId(userId);
			n.setProvider(ZOOM);
			return n;
		});
		tokens.apply(c, token);
		c.setAccountSubject(blankToNull(me.path("id").asText(null)));
		String email = blankToNull(me.path("email").asText(null));
		c.setAccountEmail(email == null ? null : email.toLowerCase(Locale.ROOT));
		String name = (me.path("first_name").asText("") + " " + me.path("last_name").asText("")).strip();
		c.setAccountName(name.isEmpty() ? null : name);
		c.setHostedDomain(blankToNull(me.path("account_id").asText(null)));
		c.setTimeZone(blankToNull(me.path("timezone").asText(null)));
		c.setStatus(CalConnection.CONNECTED);
		c.setLastError(null);
		c.setConnectedAt(Instant.now());
		connections.save(c);
		audit.record(orgId, userId, userId, CalendarAudit.ZOOM_CONNECTED, (email == null ? "Zoom account" : email) + " (Zoom)");
		return new CallbackResult(true, "Zoom is connected" + (email == null ? "." : " as " + email.toLowerCase(Locale.ROOT) + "."));
	}

	@Transactional
	public void disconnect(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = mine(p);
		if (c == null) {
			return;
		}
		String email = c.getAccountEmail();
		// Zoom links already in invites keep working; Utessa just can't make or change Zoom meetings any more.
		tokens.revokeAndDelete(c);
		audit.record(p.organizationId(), p.userId(), p.userId(), CalendarAudit.ZOOM_DISCONNECTED, email);
	}

	/* ── Meetings with a Zoom link ──────────────────────────────────── */

	/**
	 * New meeting. With {@code zoom} ticked: makes the Zoom meeting first, then saves the calendar meeting (Google or
	 * Outlook, through {@code save}) with the Zoom block in its details and no Meet / Teams link. If the calendar
	 * save fails the Zoom meeting is deleted again.
	 */
	public EventDetail create(UserPrincipal p, MeetingRequest r, Function<MeetingRequest, EventDetail> save) {
		if (r == null || !Boolean.TRUE.equals(r.zoom())) {
			return save.apply(r);
		}
		CalConnection c = check(p, r);
		Made z = makeMeeting(c, r);
		EventDetail saved;
		try {
			saved = save.apply(r.withVideo(false, ZoomLinks.withBlock(r.description(), z.url(), z.id(), z.passcode())));
		} catch (RuntimeException ex) {
			deleteQuietly(c.getId(), z.id());
			throw ex;
		}
		mark(saved.event().id(), z.url(), z.id());
		return saved;
	}

	/**
	 * Changes a meeting. {@code zoom}: true keeps (or adds) the Zoom link, false removes it, null leaves it. The Zoom
	 * meeting Utessa made is moved or renamed with the meeting; Zoom meetings made elsewhere are only linked to.
	 */
	public EventDetail update(UserPrincipal p, UUID eventId, String scope, MeetingRequest r,
			Function<MeetingRequest, EventDetail> save) {
		CalEvent e = events.findById(eventId).filter(x -> p.organizationId().equals(x.getOrganizationId())).orElse(null);
		if (r == null || e == null) {
			return save.apply(r);
		}
		boolean had = e.getZoomUrl() != null;
		boolean want = r.zoom() == null ? had : r.zoom();
		if (!want && !had) {
			return save.apply(r);
		}
		if (!want) {
			EventDetail saved = save.apply(r.withVideo(r.meet(), ZoomLinks.strip(r.description())));
			if (e.getZoomMeetingId() != null && ("ALL".equalsIgnoreCase(scope) || !recurring(e))) {
				mine(p, true).ifPresent(c -> deleteQuietly(c.getId(), e.getZoomMeetingId()));
			}
			mark(saved.event().id(), null, null);
			return saved;
		}
		String url = e.getZoomUrl();
		String id = e.getZoomMeetingId();
		String passcode = null;
		if (!had) {
			CalConnection c = check(p, r);
			Made z = makeMeeting(c, r);
			url = z.url();
			id = z.id();
			passcode = z.passcode();
		} else {
			if (r.links() != null && (r.links().patientId() != null || r.links().opportunityId() != null
					|| r.links().referralId() != null || r.links().appointmentId() != null)) {
				throw ApiException.badRequest("Zoom meetings can't be linked to patients or CRM records. Use Google Meet.");
			}
			if (id != null) {
				// Utessa made it: keep its time and topic in step (a failure here never blocks the calendar change).
				String zid = id;
				mine(p, true).ifPresent(c -> changeQuietly(c.getId(), zid, r, scope));
			}
		}
		EventDetail saved;
		try {
			saved = save.apply(r.withVideo(false, ZoomLinks.withBlock(r.description(), url, id == null ? ZoomLinks.meetingId(url) : id, passcode)));
		} catch (RuntimeException ex) {
			if (!had && id != null) {
				String zid = id;
				mine(p, true).ifPresent(c -> deleteQuietly(c.getId(), zid));
			}
			throw ex;
		}
		mark(saved.event().id(), url, id);
		return saved;
	}

	/** After a meeting is cancelled: deletes the Zoom meeting Utessa made (whole series, or a single meeting). */
	public void afterDelete(UserPrincipal p, String zoomMeetingId, boolean wholeMeeting) {
		if (zoomMeetingId == null || !wholeMeeting) {
			return;
		}
		mine(p, true).ifPresent(c -> deleteQuietly(c.getId(), zoomMeetingId));
	}

	/** What {@link #afterDelete} needs, read before the calendar row is removed. */
	@Transactional(readOnly = true)
	public String zoomMeetingOf(UserPrincipal p, UUID eventId, String scope) {
		return events.findById(eventId).filter(x -> p.organizationId().equals(x.getOrganizationId()))
				.filter(e -> e.getZoomMeetingId() != null && ("ALL".equalsIgnoreCase(scope) || !recurring(e)))
				.map(CalEvent::getZoomMeetingId).orElse(null);
	}

	private record Made(String id, String url, String passcode) {
	}

	private CalConnection check(UserPrincipal p, MeetingRequest r) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		if (r.links() != null && (r.links().patientId() != null || r.links().opportunityId() != null
				|| r.links().referralId() != null || r.links().appointmentId() != null)) {
			throw ApiException.badRequest("Zoom meetings can't be linked to patients or CRM records. Use Google Meet.");
		}
		if (Boolean.TRUE.equals(r.aiNotes())) {
			throw ApiException.badRequest("AI meeting notes need Google Meet. Turn off Zoom or AI notes.");
		}
		if (r.allDay() || r.start() == null || r.end() == null) {
			throw ApiException.badRequest("A Zoom meeting needs a start and end time (not all day).");
		}
		if (!config.isConfigured()) {
			throw ApiException.conflict("Zoom isn't set up on the server yet.");
		}
		if (!settings.zoomEnabled(p.organizationId())) {
			throw ApiException.forbidden("Your practice has turned off Zoom.");
		}
		CalConnection c = mine(p);
		if (c == null) {
			throw ApiException.conflict("Connect your Zoom account first (My profile).");
		}
		if (!c.isConnected()) {
			throw ApiException.conflict(ZoomTokens.RECONNECT_MESSAGE);
		}
		return c;
	}

	private Made makeMeeting(CalConnection c, MeetingRequest r) {
		JsonNode res;
		try {
			res = tokens.api(c.getId(), "POST", "/users/me/meetings", meetingJson(r, null));
		} catch (ZoomApiException ex) {
			throw ApiException.conflict("Zoom could not make the meeting: " + ex.getMessage());
		}
		String url = blankToNull(res.path("join_url").asText(null));
		String id = blankToNull(res.path("id").asText(null));
		if (url == null || id == null || ZoomLinks.find(url) == null) {
			throw ApiException.conflict("Zoom did not return a join link.");
		}
		return new Made(id, url, blankToNull(res.path("password").asText(null)));
	}

	/** Zoom meeting body: topic, time (wall clock in the meeting's zone) and length; repeating = no fixed time. */
	ObjectNode meetingJson(MeetingRequest r, String scope) {
		ObjectNode b = json.createObjectNode();
		String topic = r.title() == null || r.title().isBlank() ? "Meeting" : r.title().strip();
		b.put("topic", topic.length() > 200 ? topic.substring(0, 200) : topic);
		if (r.repeat() != null || "ALL".equalsIgnoreCase(scope)) {
			// One link for every meeting of the series (Zoom's "recurring, no fixed time").
			b.put("type", 3);
		} else {
			ZoneId zone = zone(r.timeZone());
			LocalDateTime start = r.start();
			long minutes = Math.max(1, Duration.between(start.atZone(zone), r.end().atZone(zone)).toMinutes());
			b.put("type", 2);
			b.put("start_time", ZOOM_TIME.format(start));
			b.put("timezone", zone.getId());
			b.put("duration", minutes);
		}
		ObjectNode s = b.putObject("settings");
		s.put("waiting_room", true);
		s.put("join_before_host", false);
		return b;
	}

	private void changeQuietly(UUID connectionId, String zoomMeetingId, MeetingRequest r, String scope) {
		try {
			ObjectNode body = meetingJson(r, scope);
			if ("ALL".equalsIgnoreCase(scope)) {
				// The whole series: only the topic changes (the Zoom meeting has no fixed time).
				body.remove("type");
			}
			tokens.api(connectionId, "PATCH", "/meetings/" + zoomMeetingId, body);
		} catch (RuntimeException ex) {
			log.warn("Zoom meeting {} could not be changed: {}", zoomMeetingId, ex.getMessage());
		}
	}

	private void deleteQuietly(UUID connectionId, String zoomMeetingId) {
		try {
			tokens.api(connectionId, "DELETE", "/meetings/" + zoomMeetingId, null);
		} catch (ZoomApiException ex) {
			if (!ex.notFound()) {
				log.warn("Zoom meeting {} could not be deleted: {}", zoomMeetingId, ex.getMessage());
			}
		} catch (RuntimeException ex) {
			log.warn("Zoom meeting {} could not be deleted: {}", zoomMeetingId, ex.getMessage());
		}
	}

	/** Saves the Zoom link on the Utessa row at once (sync would also find it in the details). */
	@Transactional
	public void mark(UUID eventId, String url, String meetingId) {
		events.findById(eventId).ifPresent(e -> {
			e.setZoomUrl(url);
			e.setZoomMeetingId(meetingId);
			events.save(e);
		});
	}

	private static boolean recurring(CalEvent e) {
		return e.getRecurringEventId() != null || e.getRecurrence() != null;
	}

	private static ZoneId zone(String id) {
		try {
			return id == null || id.isBlank() ? ZoneId.of("UTC") : ZoneId.of(id);
		} catch (RuntimeException ex) {
			return ZoneId.of("UTC");
		}
	}

	CalConnection mine(UserPrincipal p) {
		return connections.findByOrganizationIdAndUserIdAndProvider(p.organizationId(), p.userId(), ZOOM).orElse(null);
	}

	private java.util.Optional<CalConnection> mine(UserPrincipal p, boolean connectedOnly) {
		return java.util.Optional.ofNullable(mine(p)).filter(c -> !connectedOnly || c.isConnected());
	}

	private void requireReady(UUID orgId) {
		if (!config.isConfigured()) {
			throw ApiException.conflict("Zoom isn't set up on the server yet.");
		}
		if (!settings.zoomEnabled(orgId)) {
			throw ApiException.forbidden("Your practice has turned off Zoom.");
		}
	}

	private static String blankToNull(String v) {
		return v == null || v.isBlank() ? null : v;
	}
}
