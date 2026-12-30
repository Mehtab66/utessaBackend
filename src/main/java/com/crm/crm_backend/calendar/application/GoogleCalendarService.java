package com.crm.crm_backend.calendar.application;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.calendar.api.CalendarDtos.AuthorizeResponse;
import com.crm.crm_backend.calendar.api.CalendarDtos.CalendarResponse;
import com.crm.crm_backend.calendar.api.CalendarDtos.GoogleStatus;
import com.crm.crm_backend.calendar.application.GoogleClient.GoogleApiException;
import com.crm.crm_backend.calendar.domain.CalCalendar;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.infrastructure.CalCalendarRepository;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.calendar.infrastructure.CalEventRepository;
import com.crm.crm_backend.crm.application.TokenCipher;
import com.crm.crm_backend.mail.application.MailSyncService;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * A person's own Google account: connect (OAuth authorization code), status, calendars, disconnect.
 *
 * <p>Every call works on the signed-in person's own connection only. Nobody, the owner included, can read
 * or change another person's Google connection here.</p>
 */
@Service
public class GoogleCalendarService {

	private static final Logger log = LoggerFactory.getLogger(GoogleCalendarService.class);
	private static final SecureRandom RANDOM = new SecureRandom();
	private static final long STATE_TTL_SECONDS = 600;
	/** Every member can use the calendar (always-on Workspace). */
	static final String PERM = "dash";
	static final String GOOGLE = CalConnection.PROVIDER_GOOGLE;

	private final GoogleConfig config;
	private final GoogleClient client;
	private final GoogleTokens tokens;
	private final TokenCipher cipher;
	private final CalConnectionRepository connections;
	private final CalCalendarRepository calendars;
	private final CalEventRepository events;
	private final MembershipRepository memberships;
	private final CalendarSettingsService settings;
	private final CalendarAudit audit;
	private final GooglePushService push;
	private org.springframework.beans.factory.ObjectProvider<TeamMailConnector> teamMail;
	private org.springframework.beans.factory.ObjectProvider<MailSyncService> mailSync;

	@org.springframework.beans.factory.annotation.Autowired
	void setTeamMail(org.springframework.beans.factory.ObjectProvider<TeamMailConnector> teamMail) {
		this.teamMail = teamMail;
	}

	@org.springframework.beans.factory.annotation.Autowired
	void setMailSync(org.springframework.beans.factory.ObjectProvider<MailSyncService> mailSync) {
		this.mailSync = mailSync;
	}

	public GoogleCalendarService(GoogleConfig config, GoogleClient client, GoogleTokens tokens, TokenCipher cipher,
			CalConnectionRepository connections, CalCalendarRepository calendars, CalEventRepository events,
			MembershipRepository memberships,
			CalendarSettingsService settings, CalendarAudit audit, GooglePushService push) {
		this.config = config;
		this.client = client;
		this.tokens = tokens;
		this.cipher = cipher;
		this.connections = connections;
		this.calendars = calendars;
		this.events = events;
		this.memberships = memberships;
		this.settings = settings;
		this.audit = audit;
		this.push = push;
	}

	// ── status ───────────────────────────────────────────────────────────

	@Transactional(readOnly = true)
	public GoogleStatus status(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, PERM);
		CalConnection c = mine(p);
		String redirect = RoleGuard.has(p, "settings") ? config.redirectUri() : null;
		return new GoogleStatus(
				config.isConfigured(),
				settings.googleEnabled(p.organizationId()),
				c != null && c.isConnected(),
				c == null ? "NOT_CONNECTED" : c.getStatus(),
				c == null ? null : c.getAccountEmail(),
				c == null ? null : c.getAccountName(),
				c != null && c.getHostedDomain() != null,
				c == null ? null : c.getHostedDomain(),
				c == null ? null : c.getTimeZone(),
				c == null ? null : c.getConnectedAt(),
				c == null || c.isConnected() ? null : c.getLastError(),
				p.email(),
				c == null ? null : shownCalendars(c).stream().map(CalCalendar::getLastSyncedAt)
						.filter(java.util.Objects::nonNull).min(Instant::compareTo).orElse(null),
				c == null ? null : shownCalendars(c).stream().map(CalCalendar::getLastSyncError)
						.filter(java.util.Objects::nonNull).findFirst().orElse(null),
				redirect,
				c != null && c.getScopes() != null && c.getScopes().contains(GoogleClient.SCOPE_MEET_READ),
				settings.aiRules(p.organizationId()).active(),
				settings.aiRules(p.organizationId()).patientMeetings());
	}

	// ── connect (OAuth authorization code) ───────────────────────────────

	public AuthorizeResponse authorizeUrl(UserPrincipal p) {
		return authorizeUrl(p, false);
	}

	/** {@code meetTranscripts}: also ask to read Meet transcripts (phase 7, only once the practice turned on AI notes). */
	public AuthorizeResponse authorizeUrl(UserPrincipal p, boolean meetTranscripts) {
		return authorizeUrl(p, meetTranscripts, false);
	}

	/** {@code gmail}: also ask to read Gmail (Inbox). Keeps Meet access when the person already granted it. */
	public AuthorizeResponse authorizeUrl(UserPrincipal p, boolean meetTranscripts, boolean gmail) {
		RoleGuard.requireOrgAccess(p, PERM);
		if (meetTranscripts && !settings.aiRules(p.organizationId()).active()) {
			throw ApiException.forbidden("Your practice has not turned on AI meeting notes.");
		}
		requireReady(p.organizationId());
		byte[] nonce = new byte[12];
		RANDOM.nextBytes(nonce);
		String state = cipher.sign(String.join("|",
				"gcal",
				p.organizationId().toString(),
				p.userId().toString(),
				String.valueOf(Instant.now().getEpochSecond() + STATE_TTL_SECONDS),
				HexFormat.of().formatHex(nonce)));
		String url = gmail ? client.authorizeUrl(state, p.email(), meetTranscripts, true)
				: meetTranscripts ? client.authorizeUrl(state, p.email(), true) : client.authorizeUrl(state, p.email());
		return new AuthorizeResponse(url);
	}

	/** Result shown in the sign-in popup. */
	public record CallbackResult(boolean ok, String message) {
	}

	/** Handles Google's redirect. Runs without a Utessa session: identity comes only from the signed state. */
	@Transactional
	public CallbackResult handleCallback(String code, String state, String error) {
		if (error != null && !error.isBlank()) {
			return new CallbackResult(false, "access_denied".equals(error)
					? "Google was not connected because the sign-in was cancelled."
					: "Google sign-in failed: " + error);
		}
		String payload = cipher.verify(state);
		if (payload == null || code == null || code.isBlank()) {
			return new CallbackResult(false, "The Google sign-in link was not valid. Start again from Utessa.");
		}
		String[] parts = payload.split("\\|");
		UUID orgId;
		UUID userId;
		try {
			if (parts.length < 5 || !("gcal".equals(parts[0]) || TeamMailConnector.GOOGLE_STATE.equals(parts[0]))) {
				return new CallbackResult(false, "The Google sign-in link was not valid. Start again from Utessa.");
			}
			if (Long.parseLong(parts[3]) < Instant.now().getEpochSecond()) {
				return new CallbackResult(false, "The Google sign-in took too long. Start again from Utessa.");
			}
			orgId = UUID.fromString(parts[1]);
			userId = UUID.fromString(parts[2]);
		} catch (IllegalArgumentException ex) {
			return new CallbackResult(false, "The Google sign-in link was not valid. Start again from Utessa.");
		}
		Membership membership = memberships.findByUserIdAndOrganizationId(userId, orgId).orElse(null);
		if (membership == null) {
			return new CallbackResult(false, "Your Utessa account is no longer a member of this practice.");
		}
		if (!config.isConfigured() || !settings.googleEnabled(orgId)) {
			return new CallbackResult(false, "Your practice has turned off Google Calendar connections.");
		}
		TeamMailConnector team = TeamMailConnector.GOOGLE_STATE.equals(parts[0]) && teamMail != null ? teamMail.getIfAvailable() : null;
		if (TeamMailConnector.GOOGLE_STATE.equals(parts[0]) && team == null) {
			return new CallbackResult(false, "Team mailboxes are not available.");
		}
		return withTenant(orgId, userId, membership.getRole().name(),
				() -> team != null ? team.connectTeamMailbox(GOOGLE, orgId, userId, code) : connect(orgId, userId, code));
	}

	private CallbackResult connect(UUID orgId, UUID userId, String code) {
		JsonNode token;
		try {
			token = client.exchangeCode(code);
		} catch (GoogleApiException ex) {
			log.warn("Google sign-in failed: {}", ex.getMessage());
			return new CallbackResult(false, "Google sign-in failed: " + ex.getMessage());
		}
		Set<String> granted = new HashSet<>(List.of(token.path("scope").asText("").split("\\s+")));
		if (!granted.containsAll(GoogleClient.REQUIRED_SCOPES)) {
			client.revoke(token.path("access_token").asText(null));
			return new CallbackResult(false, "Utessa needs to see your calendars and manage events. "
					+ "Connect again and leave every box ticked on Google's screen.");
		}
		if (token.path("refresh_token").asText("").isBlank()) {
			return new CallbackResult(false, "Google did not give Utessa lasting access. Connect again.");
		}
		JsonNode claims = GoogleClient.idTokenClaims(token.path("id_token").asText(null));
		String subject = claims.path("sub").asText(null);
		CalConnection c = connections.findByOrganizationIdAndUserIdAndProvider(orgId, userId, GOOGLE).orElseGet(() -> {
			CalConnection n = new CalConnection();
			n.setOrganizationId(orgId);
			n.setUserId(userId);
			n.setProvider(GOOGLE);
			return n;
		});
		boolean otherAccount = c.getAccountSubject() != null && subject != null && !subject.equals(c.getAccountSubject());
		if (otherAccount) {
			// A different Google account: the old one's calendars and copied mail no longer apply, and its grant is ended.
			push.stopAll(c.getId());
			client.revoke(cipher.decrypt(c.getRefreshTokenEnc()));
			calendars.deleteAll(calendars.findByConnectionIdOrderByPrimaryDescNameAsc(c.getId()));
			dropCopiedMail(c.getId());
		}
		tokens.apply(c, token);
		c.setAccountSubject(subject);
		c.setAccountEmail(claims.path("email").asText(null));
		c.setAccountName(claims.path("name").asText(null));
		c.setHostedDomain(blankToNull(claims.path("hd").asText(null)));
		c.setStatus(CalConnection.CONNECTED);
		c.setLastError(null);
		c.setConnectedAt(Instant.now());
		connections.save(c);
		try {
			// The row isn't committed yet, so use the fresh access token directly.
			String access = token.path("access_token").asText();
			c.setTimeZone(readCalendars(c, path -> client.calendarGet(access, path)));
			c.setCalendarsReadAt(Instant.now());
			connections.save(c);
		} catch (GoogleApiException ex) {
			// Connected; the calendar list can be read again from the profile card.
			log.warn("Google calendar list could not be read after connecting: {}", ex.getMessage());
		}
		audit.record(orgId, userId, userId, CalendarAudit.CONNECTED,
				(c.getAccountEmail() == null ? "Google account" : c.getAccountEmail())
						+ (c.getHostedDomain() == null ? " (personal Google account)" : " (Google Workspace: " + c.getHostedDomain() + ")"));
		boolean gmail = granted.contains(GoogleClient.SCOPE_GMAIL_READ);
		return new CallbackResult(true, (gmail ? "Gmail and Google Calendar are connected" : "Google Calendar is connected")
				+ (c.getAccountEmail() == null ? "." : " as " + c.getAccountEmail() + "."));
	}

	// ── calendars ────────────────────────────────────────────────────────

	@Transactional(readOnly = true)
	public List<CalendarResponse> calendars(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, PERM);
		CalConnection c = mine(p);
		if (c == null) {
			return List.of();
		}
		return calendars.findByConnectionIdOrderByPrimaryDescNameAsc(c.getId()).stream().map(GoogleCalendarService::toResponse).toList();
	}

	/** Reads the calendar list from Google again (new, renamed and removed calendars). */
	@Transactional
	public List<CalendarResponse> refreshCalendars(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, PERM);
		CalConnection c = requireConnected(p);
		try {
			UUID id = c.getId();
			String tz = readCalendars(c, path -> tokens.calendarGet(id, path));
			// A targeted update: a token refresh may have just saved new tokens on this row in its own transaction.
			connections.markCalendarsRead(id, tz, Instant.now());
		} catch (GoogleApiException ex) {
			throw ApiException.conflict("Google calendars could not be read: " + ex.getMessage());
		}
		return calendars(p);
	}

	@Transactional
	public CalendarResponse setShown(UserPrincipal p, UUID calendarId, boolean shown) {
		RoleGuard.requireOrgAccess(p, PERM);
		CalConnection c = requireConnected(p);
		CalCalendar cal = calendars.findByIdAndOrganizationIdAndConnectionId(calendarId, p.organizationId(), c.getId())
				.orElseThrow(() -> ApiException.notFound("Calendar not found."));
		boolean was = cal.isShown();
		cal.setShown(shown);
		if (was && !shown) {
			// Hidden: Google stops sending notices, and Utessa keeps no copy of its events.
			// Showing it again starts a fresh full sync (and a new channel).
			push.stop(cal);
			events.deleteByCalendarId(cal.getId());
			cal.setSyncToken(null);
			cal.setSyncStatus("NOT_SYNCED");
			cal.setLastSyncedAt(null);
			cal.setLastSyncError(null);
			cal.setSyncFailures(0);
			cal.setNextSyncAfter(null);
		}
		return toResponse(calendars.save(cal));
	}

	/** Saves the account's calendar list and returns the primary calendar's time zone (or the current one). */
	private String readCalendars(CalConnection c, Function<String, JsonNode> fetch) {
		Map<String, CalCalendar> existing = new HashMap<>();
		calendars.findByConnectionIdOrderByPrimaryDescNameAsc(c.getId()).forEach(x -> existing.put(x.getProviderCalendarId(), x));
		List<CalCalendar> keep = new ArrayList<>();
		String timeZone = c.getTimeZone();
		String pageToken = null;
		int pages = 0;
		do {
			String path = "/users/me/calendarList?minAccessRole=freeBusyReader&maxResults=250"
					+ (pageToken == null ? "" : "&pageToken=" + GoogleClient.enc(pageToken));
			JsonNode page = fetch.apply(path);
			for (JsonNode item : page.path("items")) {
				String id = item.path("id").asText(null);
				if (id == null || item.path("deleted").asBoolean(false)) {
					continue;
				}
				CalCalendar cal = existing.remove(id);
				boolean isNew = cal == null;
				if (isNew) {
					cal = new CalCalendar();
					cal.setOrganizationId(c.getOrganizationId());
					cal.setConnectionId(c.getId());
					cal.setProviderCalendarId(id);
				}
				String name = item.path("summaryOverride").asText(item.path("summary").asText(id));
				cal.setName(name.length() > 255 ? name.substring(0, 255) : name);
				cal.setColor(blankToNull(item.path("backgroundColor").asText(null)));
				cal.setAccessRole(item.path("accessRole").asText("reader"));
				cal.setPrimary(item.path("primary").asBoolean(false));
				cal.setTimeZone(blankToNull(item.path("timeZone").asText(null)));
				if (isNew) {
					// Start with what the person already shows in Google Calendar.
					cal.setShown(cal.isPrimary() || item.path("selected").asBoolean(false));
				}
				if (cal.isPrimary() && cal.getTimeZone() != null) {
					timeZone = cal.getTimeZone();
				}
				keep.add(cal);
			}
			pageToken = page.path("nextPageToken").asText(null);
			pages++;
		} while (pageToken != null && !pageToken.isBlank() && pages < 20);
		calendars.saveAll(keep);
		// Calendars removed in Google (or no longer shared): close their channels first.
		existing.values().forEach(push::stop);
		calendars.deleteAll(existing.values());
		return timeZone;
	}

	// ── disconnect ───────────────────────────────────────────────────────

	@Transactional
	public void disconnect(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, PERM);
		CalConnection c = mine(p);
		if (c == null) {
			return;
		}
		String email = c.getAccountEmail();
		// Close push channels while the tokens still work.
		push.stopAll(c.getId());
		tokens.revokeAndDelete(c);
		audit.record(p.organizationId(), p.userId(), p.userId(), CalendarAudit.DISCONNECTED, email);
	}

	// ── helpers ──────────────────────────────────────────────────────────

	private List<CalCalendar> shownCalendars(CalConnection c) {
		return calendars.findByConnectionIdAndShownTrue(c.getId());
	}

		private CalConnection mine(UserPrincipal p) {
		return connections.findByOrganizationIdAndUserIdAndProvider(p.organizationId(), p.userId(), GOOGLE).orElse(null);
	}

	private CalConnection requireConnected(UserPrincipal p) {
		CalConnection c = mine(p);
		if (c == null) {
			throw ApiException.conflict("Connect your Google account first.");
		}
		if (!c.isConnected()) {
			throw ApiException.conflict(GoogleTokens.RECONNECT_MESSAGE);
		}
		return c;
	}

	private void requireReady(UUID orgId) {
		if (!config.isConfigured()) {
			throw ApiException.conflict("Google Calendar isn't set up on the server yet.");
		}
		if (!settings.googleEnabled(orgId)) {
			throw ApiException.forbidden("Your practice has turned off Google Calendar connections.");
		}
	}

	static CalendarResponse toResponse(CalCalendar c) {
		return new CalendarResponse(c.getId(), c.getName(), c.getColor(), c.getAccessRole(), c.isPrimary(), c.isShown(),
				c.getTimeZone(), c.getSyncStatus(), c.getLastSyncedAt(), c.getLastSyncError(),
				c.hasLivePush(Instant.now()), c.isShown() ? c.getPushError() : null);
	}

	private void dropCopiedMail(UUID connectionId) {
		if (mailSync == null || connectionId == null) {
			return;
		}
		MailSyncService sync = mailSync.getIfAvailable();
		if (sync != null) {
			sync.dropCopiedMail(connectionId);
		}
	}

	private static String blankToNull(String v) {
		return v == null || v.isBlank() ? null : v;
	}

	/** Runs with the given tenant, then restores whatever tenant the caller had. */
	private static <T> T withTenant(UUID orgId, UUID userId, String role, Supplier<T> work) {
		UUID prevOrg = TenantContext.getOrganizationId();
		UUID prevUser = TenantContext.getUserId();
		String prevRole = TenantContext.getRole();
		TenantContext.set(orgId, userId, role);
		try {
			return work.get();
		} finally {
			if (prevOrg == null) {
				TenantContext.clear();
			} else {
				TenantContext.set(prevOrg, prevUser, prevRole);
			}
		}
	}
}
