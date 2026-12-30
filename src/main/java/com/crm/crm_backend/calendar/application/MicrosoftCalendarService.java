package com.crm.crm_backend.calendar.application;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.calendar.api.CalendarDtos.AuthorizeResponse;
import com.crm.crm_backend.calendar.api.CalendarDtos.CalendarResponse;
import com.crm.crm_backend.calendar.api.CalendarDtos.MicrosoftStatus;
import com.crm.crm_backend.calendar.api.CalendarDtos.SyncSummary;
import com.crm.crm_backend.calendar.application.GoogleCalendarService.CallbackResult;
import com.crm.crm_backend.calendar.application.MicrosoftClient.MicrosoftApiException;
import com.crm.crm_backend.calendar.domain.CalCalendar;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.domain.CalEvent;
import com.crm.crm_backend.calendar.domain.CalEventAttendee;
import com.crm.crm_backend.calendar.domain.CalSyncLog;
import com.crm.crm_backend.calendar.infrastructure.CalCalendarRepository;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.calendar.infrastructure.CalEventAttendeeRepository;
import com.crm.crm_backend.calendar.infrastructure.CalEventRepository;
import com.crm.crm_backend.calendar.infrastructure.CalSyncLogRepository;
import com.crm.crm_backend.crm.application.TokenCipher;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.fasterxml.jackson.databind.JsonNode;

import jakarta.annotation.PostConstruct;

/**
 * A person's own Microsoft 365 / Outlook calendar (phase 8): connect (OAuth authorization code), status, calendars,
 * sync (Microsoft → Utessa), disconnect. Events go into the same tables as Google's, so every calendar view shows
 * them. Like Google, only the signed-in person's own connection is used.
 *
 * <p>Sync reads each shown calendar's view from 30 days back to 180 days ahead in UTC and removes what is gone.</p>
 */
@Service
public class MicrosoftCalendarService {

	private static final Logger log = LoggerFactory.getLogger(MicrosoftCalendarService.class);
	private static final SecureRandom RANDOM = new SecureRandom();
	private static final long STATE_TTL_SECONDS = 600;
	private org.springframework.beans.factory.ObjectProvider<TeamMailConnector> teamMail;
	private org.springframework.beans.factory.ObjectProvider<com.crm.crm_backend.mail.application.MailSyncService> mailSync;

	@org.springframework.beans.factory.annotation.Autowired
	void setTeamMail(org.springframework.beans.factory.ObjectProvider<TeamMailConnector> teamMail) {
		this.teamMail = teamMail;
	}

	@org.springframework.beans.factory.annotation.Autowired
	void setMailSync(org.springframework.beans.factory.ObjectProvider<com.crm.crm_backend.mail.application.MailSyncService> mailSync) {
		this.mailSync = mailSync;
	}
	static final String MS = CalConnection.PROVIDER_MICROSOFT;
	static final String ORIGIN_MICROSOFT = "MICROSOFT";
	static final Duration PAST = Duration.ofDays(30);
	static final Duration AHEAD = Duration.ofDays(180);
	private static final int MAX_PAGES = 25;
	private static final String SELECT = "id,subject,bodyPreview,body,location,start,end,isAllDay,isCancelled,showAs,sensitivity,"
			+ "organizer,isOrganizer,responseStatus,webLink,onlineMeeting,onlineMeetingUrl,isOnlineMeeting,iCalUId,"
			+ "seriesMasterId,type,attendees,changeKey,isReminderOn,reminderMinutesBeforeStart,originalStart,lastModifiedDateTime";

	private final MicrosoftConfig config;
	private final MicrosoftClient client;
	private final MicrosoftTokens tokens;
	private final TokenCipher cipher;
	private final CalConnectionRepository connections;
	private final CalCalendarRepository calendars;
	private final CalEventRepository events;
	private final CalEventAttendeeRepository attendees;
	private final CalSyncLogRepository syncLog;
	private final MembershipRepository memberships;
	private final CalendarSettingsService settings;
	private final CalendarAudit audit;
	private final TransactionTemplate tx;
	private final com.crm.crm_backend.projects.infrastructure.PmProjectRepository projects;
	private final ConcurrentHashMap<UUID, ReentrantLock> locks = new ConcurrentHashMap<>();

	public MicrosoftCalendarService(MicrosoftConfig config, MicrosoftClient client, MicrosoftTokens tokens,
			TokenCipher cipher, CalConnectionRepository connections, CalCalendarRepository calendars,
			CalEventRepository events, CalEventAttendeeRepository attendees, CalSyncLogRepository syncLog,
			MembershipRepository memberships, CalendarSettingsService settings, CalendarAudit audit,
			PlatformTransactionManager txManager, com.crm.crm_backend.projects.infrastructure.PmProjectRepository projects) {
		this.projects = projects;
		this.config = config;
		this.client = client;
		this.tokens = tokens;
		this.cipher = cipher;
		this.connections = connections;
		this.calendars = calendars;
		this.events = events;
		this.attendees = attendees;
		this.syncLog = syncLog;
		this.memberships = memberships;
		this.settings = settings;
		this.audit = audit;
		this.tx = new TransactionTemplate(txManager);
	}

	/** Lets the practice settings remove Microsoft connections (turning Microsoft off, a member leaving). */
	@PostConstruct
	void register() {
		settings.setMicrosoftDisconnect(connections::delete);
	}

	/* ── Status and connect ─────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public MicrosoftStatus status(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = mine(p);
		List<CalCalendar> shown = c == null ? List.of() : calendars.findByConnectionIdAndShownTrue(c.getId());
		return new MicrosoftStatus(config.isConfigured(), settings.microsoftEnabled(p.organizationId()),
				c != null && c.isConnected(), c == null ? "NOT_CONNECTED" : c.getStatus(),
				c == null ? null : c.getAccountEmail(), c == null ? null : c.getAccountName(),
				c == null ? null : c.getConnectedAt(), c == null || c.isConnected() ? null : c.getLastError(),
				shown.stream().map(CalCalendar::getLastSyncedAt).filter(Objects::nonNull).min(Instant::compareTo).orElse(null),
				shown.stream().map(CalCalendar::getLastSyncError).filter(Objects::nonNull).findFirst().orElse(null),
				RoleGuard.has(p, "settings") ? config.redirectUri() : null);
	}

	public AuthorizeResponse authorizeUrl(UserPrincipal p) {
		return authorizeUrl(p, false);
	}

	/** {@code mail}: also ask to read Outlook mail (Inbox). The signed state remembers it for the code exchange. */
	public AuthorizeResponse authorizeUrl(UserPrincipal p, boolean mail) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		requireReady(p.organizationId());
		// Asking again without Mail.Read would drop mail access the person already gave.
		boolean wantMail = mail || mailGranted(mine(p));
		byte[] nonce = new byte[12];
		RANDOM.nextBytes(nonce);
		String state = cipher.sign(String.join("|", "mcal", p.organizationId().toString(), p.userId().toString(),
				String.valueOf(Instant.now().getEpochSecond() + STATE_TTL_SECONDS), HexFormat.of().formatHex(nonce),
				wantMail ? "mail" : "cal"));
		return new AuthorizeResponse(wantMail ? client.authorizeUrl(state, p.email(), true) : client.authorizeUrl(state, p.email()));
	}

	private static boolean mailGranted(CalConnection c) {
		return c != null && c.isConnected() && MicrosoftClient.hasMail(c.getScopes());
	}

	/** Handles Microsoft's redirect. Runs without a Utessa session: identity comes only from the signed state. */
	@Transactional
	public CallbackResult handleCallback(String code, String state, String error, String errorDescription) {
		if (error != null && !error.isBlank()) {
			return new CallbackResult(false, "access_denied".equals(error)
					? "Microsoft 365 was not connected because the sign-in was cancelled."
					: "Microsoft sign-in failed: " + (errorDescription == null || errorDescription.isBlank() ? error : firstLine(errorDescription)));
		}
		String payload = cipher.verify(state);
		if (payload == null || code == null || code.isBlank()) {
			return new CallbackResult(false, "The Microsoft sign-in link was not valid. Start again from Utessa.");
		}
		String[] parts = payload.split("\\|");
		UUID orgId;
		UUID userId;
		boolean mail = parts.length > 5 && "mail".equals(parts[5]);
		try {
			if (parts.length < 5 || !("mcal".equals(parts[0]) || TeamMailConnector.MICROSOFT_STATE.equals(parts[0]))) {
				return new CallbackResult(false, "The Microsoft sign-in link was not valid. Start again from Utessa.");
			}
			if (Long.parseLong(parts[3]) < Instant.now().getEpochSecond()) {
				return new CallbackResult(false, "The Microsoft sign-in took too long. Start again from Utessa.");
			}
			orgId = UUID.fromString(parts[1]);
			userId = UUID.fromString(parts[2]);
		} catch (IllegalArgumentException ex) {
			return new CallbackResult(false, "The Microsoft sign-in link was not valid. Start again from Utessa.");
		}
		Membership membership = memberships.findByUserIdAndOrganizationId(userId, orgId).orElse(null);
		if (membership == null) {
			return new CallbackResult(false, "Your Utessa account is no longer a member of this practice.");
		}
		if (!config.isConfigured() || !settings.microsoftEnabled(orgId)) {
			return new CallbackResult(false, "Your practice has turned off Microsoft 365 calendar connections.");
		}
		UUID prevOrg = TenantContext.getOrganizationId();
		UUID prevUser = TenantContext.getUserId();
		String prevRole = TenantContext.getRole();
		TeamMailConnector team = TeamMailConnector.MICROSOFT_STATE.equals(parts[0]) && teamMail != null ? teamMail.getIfAvailable() : null;
		if (TeamMailConnector.MICROSOFT_STATE.equals(parts[0]) && team == null) {
			return new CallbackResult(false, "Team mailboxes are not available.");
		}
		TenantContext.set(orgId, userId, membership.getRole().name());
		try {
			return team != null ? team.connectTeamMailbox(MS, orgId, userId, code) : connect(orgId, userId, code, mail);
		} finally {
			if (prevOrg == null) {
				TenantContext.clear();
			} else {
				TenantContext.set(prevOrg, prevUser, prevRole);
			}
		}
	}

	private CallbackResult connect(UUID orgId, UUID userId, String code, boolean mail) {
		JsonNode token;
		try {
			token = mail ? client.exchangeCode(code, true) : client.exchangeCode(code);
		} catch (MicrosoftApiException ex) {
			log.warn("Microsoft sign-in failed: {}", ex.getMessage());
			return new CallbackResult(false, "Microsoft sign-in failed: " + ex.getMessage());
		}
		String granted = token.path("scope").asText("");
		if (!granted.toLowerCase(Locale.ROOT).contains(MicrosoftClient.REQUIRED_SCOPE.toLowerCase(Locale.ROOT))) {
			return new CallbackResult(false, "Utessa needs to read and manage your calendar. Connect again and accept every permission.");
		}
		if (token.path("refresh_token").asText("").isBlank()) {
			return new CallbackResult(false, "Microsoft did not give Utessa lasting access. Connect again.");
		}
		JsonNode claims = GoogleClient.idTokenClaims(token.path("id_token").asText(null));
		String subject = claims.path("oid").asText(claims.path("sub").asText(null));
		String email = claims.path("email").asText(claims.path("preferred_username").asText(null));
		CalConnection c = connections.findByOrganizationIdAndUserIdAndProvider(orgId, userId, MS).orElseGet(() -> {
			CalConnection n = new CalConnection();
			n.setOrganizationId(orgId);
			n.setUserId(userId);
			n.setProvider(MS);
			return n;
		});
		if (c.getAccountSubject() != null && subject != null && !subject.equals(c.getAccountSubject())) {
			// A different Microsoft account: the old one's calendars and copied mail no longer apply.
			calendars.deleteAll(calendars.findByConnectionIdOrderByPrimaryDescNameAsc(c.getId()));
			dropCopiedMail(c.getId());
		}
		tokens.apply(c, token);
		c.setAccountSubject(subject);
		c.setAccountEmail(email == null ? null : email.toLowerCase(Locale.ROOT));
		c.setAccountName(claims.path("name").asText(null));
		// Work or school account (tenant id); Microsoft's personal-account tenant is a fixed id.
		String tid = claims.path("tid").asText(null);
		c.setHostedDomain("9188040d-6c67-4c5b-b112-36a304b66dad".equals(tid) ? null : tid);
		c.setStatus(CalConnection.CONNECTED);
		c.setLastError(null);
		c.setConnectedAt(Instant.now());
		connections.save(c);
		try {
			String access = token.path("access_token").asText();
			readCalendars(c, path -> client.graphGet(access, path));
			c.setCalendarsReadAt(Instant.now());
			connections.save(c);
		} catch (MicrosoftApiException ex) {
			log.warn("Microsoft calendar list could not be read after connecting: {}", ex.getMessage());
		}
		audit.record(orgId, userId, userId, CalendarAudit.MS_CONNECTED,
				(c.getAccountEmail() == null ? "Microsoft account" : c.getAccountEmail()) + " (Microsoft 365)");
		return new CallbackResult(true, (MicrosoftClient.hasMail(granted) ? "Outlook email and calendar are connected" : "Outlook Calendar is connected")
				+ (c.getAccountEmail() == null ? "." : " as " + c.getAccountEmail() + "."));
	}

	@Transactional
	public void disconnect(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = mine(p);
		if (c == null) {
			return;
		}
		String email = c.getAccountEmail();
		// Microsoft has no token revoke endpoint for this flow: the tokens are deleted here (the person can also
		// remove Utessa under their Microsoft account's app permissions).
		connections.delete(c);
		audit.record(p.organizationId(), p.userId(), p.userId(), CalendarAudit.MS_DISCONNECTED, email);
	}

	/* ── Calendars ──────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<CalendarResponse> calendars(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = mine(p);
		if (c == null) {
			return List.of();
		}
		return calendars.findByConnectionIdOrderByPrimaryDescNameAsc(c.getId()).stream().map(GoogleCalendarService::toResponse).toList();
	}

	@Transactional
	public List<CalendarResponse> refreshCalendars(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = requireConnected(p);
		try {
			UUID id = c.getId();
			readCalendars(c, path -> tokens.get(id, path));
			connections.markCalendarsRead(id, c.getTimeZone(), Instant.now());
		} catch (MicrosoftApiException ex) {
			throw ApiException.conflict("Outlook calendars could not be read: " + ex.getMessage());
		}
		return calendars(p);
	}

	@Transactional
	public CalendarResponse setShown(UserPrincipal p, UUID calendarId, boolean shown) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = requireConnected(p);
		CalCalendar cal = calendars.findByIdAndOrganizationIdAndConnectionId(calendarId, p.organizationId(), c.getId())
				.orElseThrow(() -> ApiException.notFound("Calendar not found."));
		boolean was = cal.isShown();
		cal.setShown(shown);
		if (was && !shown) {
			events.deleteByCalendarId(cal.getId());
			cal.setSyncStatus("NOT_SYNCED");
			cal.setLastSyncedAt(null);
			cal.setLastSyncError(null);
			cal.setSyncFailures(0);
			cal.setNextSyncAfter(null);
		}
		return GoogleCalendarService.toResponse(calendars.save(cal));
	}

	private void readCalendars(CalConnection c, Function<String, JsonNode> fetch) {
		Map<String, CalCalendar> existing = new HashMap<>();
		calendars.findByConnectionIdOrderByPrimaryDescNameAsc(c.getId()).forEach(x -> existing.put(x.getProviderCalendarId(), x));
		List<CalCalendar> keep = new ArrayList<>();
		String next = "/me/calendars?$top=100&$select=id,name,hexColor,isDefaultCalendar,canEdit,owner";
		int pages = 0;
		while (next != null && pages < 10) {
			JsonNode page = fetch.apply(next);
			for (JsonNode item : page.path("value")) {
				String id = item.path("id").asText(null);
				if (id == null) {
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
				String name = item.path("name").asText(id);
				cal.setName(name.length() > 255 ? name.substring(0, 255) : name);
				String color = item.path("hexColor").asText("");
				cal.setColor(color.isBlank() ? "#2F6FDE" : color);
				boolean primary = item.path("isDefaultCalendar").asBoolean(false);
				String owner = item.path("owner").path("address").asText("");
				boolean canEdit = item.path("canEdit").asBoolean(false);
				cal.setAccessRole(!canEdit ? "reader" : primary || owner.equalsIgnoreCase(String.valueOf(c.getAccountEmail())) ? "owner" : "writer");
				cal.setPrimary(primary);
				if (isNew) {
					cal.setShown(primary);
				}
				keep.add(cal);
			}
			String link = page.path("@odata.nextLink").asText(null);
			next = link == null || link.isBlank() ? null : link;
			pages++;
		}
		calendars.saveAll(keep);
		calendars.deleteAll(existing.values());
	}

	/* ── Sync (Microsoft → Utessa) ──────────────────────────────────── */

	/** What one calendar's sync did. */
	public record Outcome(boolean ok, boolean skipped, int changed, int removed, String error) {
	}

	/** Syncs the person's shown Outlook calendars now ("Sync now" and when the Calendar page opens). */
	public SyncSummary syncNow(UserPrincipal p, long maxAgeSeconds) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = requireConnected(p);
		Instant now = Instant.now();
		Duration age = Duration.ofSeconds(Math.max(10, maxAgeSeconds));
		int count = 0;
		int changed = 0;
		int removed = 0;
		int failed = 0;
		List<String> errors = new ArrayList<>();
		for (CalCalendar cal : calendars.findByConnectionIdAndShownTrue(c.getId())) {
			if (cal.getLastSyncedAt() != null && cal.getLastSyncedAt().plus(age).isAfter(now) && cal.getLastSyncError() == null) {
				continue;
			}
			Outcome o = syncCalendar(cal.getId());
			if (o.skipped()) {
				continue;
			}
			count++;
			changed += o.changed();
			removed += o.removed();
			if (!o.ok()) {
				failed++;
				errors.add(cal.getName() + ": " + o.error());
			}
		}
		Instant last = calendars.findByConnectionIdAndShownTrue(c.getId()).stream().map(CalCalendar::getLastSyncedAt)
				.filter(Objects::nonNull).min(Instant::compareTo).orElse(null);
		return new SyncSummary(count, changed, removed, failed, errors, last);
	}

	/** One full read of a shown calendar's window. Never runs twice at once for the same calendar. */
	public Outcome syncCalendar(UUID calendarId) {
		ReentrantLock lock = locks.computeIfAbsent(calendarId, k -> new ReentrantLock());
		if (!lock.tryLock()) {
			return new Outcome(true, true, 0, 0, null);
		}
		long started = System.currentTimeMillis();
		try {
			CalCalendar cal = calendars.findById(calendarId).orElse(null);
			if (cal == null || !cal.isShown()) {
				return new Outcome(true, true, 0, 0, null);
			}
			CalConnection c = connections.findById(cal.getConnectionId()).orElse(null);
			if (c == null || !c.isConnected() || !MS.equals(c.getProvider())) {
				return new Outcome(true, true, 0, 0, null);
			}
			Instant now = Instant.now();
			String from = now.minus(PAST).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString();
			String to = now.plus(AHEAD).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString();
			String next = "/me/calendars/" + GoogleClient.enc(cal.getProviderCalendarId()) + "/calendarView?startDateTime="
					+ GoogleClient.enc(from) + "&endDateTime=" + GoogleClient.enc(to) + "&$top=200&$select=" + SELECT
					+ "&$expand=" + GoogleClient.enc("singleValueExtendedProperties($filter=id eq '" + MicrosoftMeetingService.PROP_KIND
							+ "' or id eq '" + MicrosoftMeetingService.PROP_PROJECT + "')");
			Set<String> seen = new HashSet<>();
			int changed = 0;
			int pages = 0;
			try {
				while (next != null && pages < MAX_PAGES) {
					JsonNode page = tokens.get(c.getId(), next);
					List<JsonNode> items = new ArrayList<>();
					page.path("value").forEach(items::add);
					changed += tx.execute(s -> {
						int n = 0;
						for (JsonNode item : items) {
							String id = item.path("id").asText(null);
							if (id == null || item.path("isCancelled").asBoolean(false)) {
								continue;
							}
							seen.add(id);
							if (upsert(c, cal, item, false) != null) {
								n++;
							}
						}
						return n;
					});
					String link = page.path("@odata.nextLink").asText(null);
					next = link == null || link.isBlank() ? null : link;
					pages++;
				}
			} catch (MicrosoftApiException | ApiException ex) {
				String message = cut(ex.getMessage(), 500);
				tx.executeWithoutResult(s -> {
					calendars.findById(calendarId).ifPresent(x -> {
						int failures = x.getSyncFailures() + 1;
						x.setSyncFailures(failures);
						x.setSyncStatus("ERROR");
						x.setLastSyncError(message);
						x.setNextSyncAfter(Instant.now().plus(Duration.ofMinutes(Math.min(60, 1L << Math.min(failures, 6)))));
						calendars.save(x);
					});
					writeLog(c, calendarId, "SYNC", "FAILED", 0, 0, message, started);
				});
				return new Outcome(false, false, 0, 0, message);
			}
			boolean complete = next == null;
			int removed = tx.execute(s -> {
				int gone = 0;
				if (complete) {
					List<UUID> drop = new ArrayList<>();
					for (Object[] row : events.findIdAndProviderIdByCalendarId(calendarId)) {
						if (!seen.contains((String) row[1])) {
							drop.add((UUID) row[0]);
						}
					}
					if (!drop.isEmpty()) {
						drop.forEach(attendees::deleteByEventId);
						gone = events.deleteByIds(drop);
					}
				}
				calendars.findById(calendarId).ifPresent(x -> {
					x.setSyncStatus("OK");
					x.setLastSyncedAt(Instant.now());
					x.setLastSyncError(null);
					x.setSyncFailures(0);
					x.setNextSyncAfter(null);
					calendars.save(x);
				});
				return gone;
			});
			int total = changed;
			tx.executeWithoutResult(s -> writeLog(c, calendarId, "SYNC", "OK", total, removed, null, started));
			return new Outcome(true, false, changed, removed, null);
		} finally {
			lock.unlock();
		}
	}

	/**
	 * Saves one Graph event on its calendar; returns the row, or null when nothing changed (same changeKey).
	 * {@code force}: Microsoft's answer to a change made in Utessa, so it always replaces the row.
	 */
	CalEvent upsert(CalConnection c, CalCalendar cal, JsonNode item, boolean force) {
		String id = item.path("id").asText();
		CalEvent e = events.findByCalendarIdAndProviderEventId(cal.getId(), id).orElse(null);
		String changeKey = blankToNull(item.path("changeKey").asText(null));
		if (!force && e != null && changeKey != null && changeKey.equals(e.getEtag())) {
			return null;
		}
		if (e == null) {
			e = new CalEvent();
			e.setOrganizationId(c.getOrganizationId());
			e.setConnectionId(c.getId());
			e.setCalendarId(cal.getId());
			e.setProviderEventId(id);
			e.setOrigin(ORIGIN_MICROSOFT);
		}
		boolean allDay = item.path("isAllDay").asBoolean(false);
		Instant start = utc(item.path("start").path("dateTime").asText(null));
		Instant end = utc(item.path("end").path("dateTime").asText(null));
		if (start == null) {
			return null;
		}
		if (end == null || end.isBefore(start)) {
			end = start;
		}
		e.setAllDay(allDay);
		if (allDay) {
			LocalDate sd = LocalDate.ofInstant(start, ZoneOffset.UTC);
			LocalDate ed = LocalDate.ofInstant(end, ZoneOffset.UTC);
			if (!ed.isAfter(sd)) {
				ed = sd.plusDays(1);
			}
			e.setStartDate(sd);
			e.setEndDate(ed);
		} else {
			e.setStartDate(null);
			e.setEndDate(null);
		}
		e.setStartsAt(start);
		e.setEndsAt(end);
		e.setTimeZone(c.getTimeZone());
		e.setTitle(cut(blankToNull(item.path("subject").asText(null)), 500));
		String body = item.path("body").path("contentType").asText("").equalsIgnoreCase("text")
				? item.path("body").path("content").asText(null) : item.path("bodyPreview").asText(null);
		e.setDescription(cut(blankToNull(body == null ? null : body.strip()), 8000));
		e.setLocation(cut(blankToNull(item.path("location").path("displayName").asText(null)), 1000));
		e.setStatus("confirmed");
		String sensitivity = item.path("sensitivity").asText("normal");
		e.setVisibility("private".equals(sensitivity) || "confidential".equals(sensitivity) ? "private" : null);
		e.setTransparency("free".equals(item.path("showAs").asText("")) ? "transparent" : null);
		JsonNode organizer = item.path("organizer").path("emailAddress");
		e.setOrganizerEmail(cut(blankToNull(organizer.path("address").asText(null)), 320));
		e.setOrganizerName(cut(blankToNull(organizer.path("name").asText(null)), 255));
		e.setOrganizerSelf(item.path("isOrganizer").asBoolean(false));
		e.setMyResponse(response(item.path("responseStatus").path("response").asText(null)));
		e.setHtmlLink(cut(blankToNull(item.path("webLink").asText(null)), 2000));
		String join = blankToNull(item.path("onlineMeeting").path("joinUrl").asText(null));
		if (join == null) {
			join = blankToNull(item.path("onlineMeetingUrl").asText(null));
		}
		e.setMeetUrl(cut(join, 500));
		e.setZoomUrl(cut(ZoomLinks.find(item.path("location").path("displayName").asText(null),
				item.path("body").path("content").asText(null)), 500));
		boolean online = item.path("isOnlineMeeting").asBoolean(false);
		e.setMeetWanted(online || join != null);
		e.setMeetStatus(join != null ? CalEvent.MEET_READY : CalEvent.MEET_NONE);
		e.setIcalUid(cut(blankToNull(item.path("iCalUId").asText(null)), 1024));
		e.setRecurringEventId(cut(blankToNull(item.path("seriesMasterId").asText(null)), 1024));
		e.setOriginalStartAt(utc(item.path("originalStart").asText(null)));
		e.setEtag(changeKey);
		e.setReminderMinutes(item.path("isReminderOn").asBoolean(false) && item.has("reminderMinutesBeforeStart")
				? item.path("reminderMinutesBeforeStart").asInt() : null);
		e.setProviderUpdatedAt(utc(item.path("lastModifiedDateTime").asText(null)));
		// Team meeting type set in Utessa (kept by Outlook on the event and every occurrence of its series).
		for (JsonNode prop : item.path("singleValueExtendedProperties")) {
			String pid = prop.path("id").asText("");
			String value = blankToNull(prop.path("value").asText(null));
			if (pid.equalsIgnoreCase(MicrosoftMeetingService.PROP_KIND)) {
				e.setMeetingKind(TeamMeetingService.isKind(value) ? value : null);
			} else if (pid.equalsIgnoreCase(MicrosoftMeetingService.PROP_PROJECT)) {
				UUID project = null;
				try {
					project = value == null ? null : UUID.fromString(value);
				} catch (IllegalArgumentException ex) {
					project = null;
				}
				e.setProjectId(project != null && projects.findByIdAndOrganizationId(project, c.getOrganizationId()).isPresent() ? project : null);
			}
		}
		if (e.getMeetingKind() == null) {
			e.setProjectId(null);
		}
		events.save(e);
		replaceAttendees(c, e, item.path("attendees"));
		return e;
	}

	private void replaceAttendees(CalConnection c, CalEvent e, JsonNode list) {
		attendees.deleteByEventId(e.getId());
		List<CalEventAttendee> save = new ArrayList<>();
		String self = c.getAccountEmail() == null ? "" : c.getAccountEmail();
		boolean hasOrganizer = false;
		for (JsonNode a : list) {
			String email = blankToNull(a.path("emailAddress").path("address").asText(null));
			if (email == null) {
				continue;
			}
			CalEventAttendee row = new CalEventAttendee();
			row.setOrganizationId(e.getOrganizationId());
			row.setEventId(e.getId());
			row.setEmail(cut(email.toLowerCase(Locale.ROOT), 320));
			row.setDisplayName(cut(blankToNull(a.path("emailAddress").path("name").asText(null)), 255));
			row.setResponseStatus(response(a.path("status").path("response").asText(null)));
			row.setOptional("optional".equals(a.path("type").asText("")));
			row.setResource("resource".equals(a.path("type").asText("")));
			row.setSelf(email.equalsIgnoreCase(self));
			boolean isOrganizer = email.equalsIgnoreCase(String.valueOf(e.getOrganizerEmail()));
			row.setOrganizer(isOrganizer);
			hasOrganizer |= isOrganizer;
			save.add(row);
		}
		if (!save.isEmpty() && !hasOrganizer && e.getOrganizerEmail() != null) {
			CalEventAttendee org = new CalEventAttendee();
			org.setOrganizationId(e.getOrganizationId());
			org.setEventId(e.getId());
			org.setEmail(e.getOrganizerEmail().toLowerCase(Locale.ROOT));
			org.setDisplayName(e.getOrganizerName());
			org.setResponseStatus("accepted");
			org.setOrganizer(true);
			org.setSelf(e.isOrganizerSelf());
			save.add(0, org);
		}
		attendees.saveAll(save);
	}

	/** Microsoft's answer words → the words the views already use (Google's). */
	static String response(String ms) {
		if (ms == null) {
			return null;
		}
		return switch (ms) {
			case "accepted", "organizer" -> "accepted";
			case "tentativelyAccepted" -> "tentative";
			case "declined" -> "declined";
			default -> "needsAction";
		};
	}

	/** Graph gives "2026-12-15T15:00:00.0000000" in UTC (the Prefer header asks for UTC). */
	static Instant utc(String value) {
		if (value == null || value.isBlank()) {
			return null;
		}
		try {
			if (value.endsWith("Z") || value.lastIndexOf('+') > 10) {
				return java.time.OffsetDateTime.parse(value).toInstant();
			}
			String v = value.length() > 19 ? value.substring(0, 19) : value;
			return LocalDateTime.parse(v).toInstant(ZoneOffset.UTC);
		} catch (Exception ex) {
			return null;
		}
	}

	private void writeLog(CalConnection c, UUID calendarId, String action, String result, int changed, int removed,
			String error, long started) {
		CalSyncLog l = new CalSyncLog();
		l.setOrganizationId(c.getOrganizationId());
		l.setConnectionId(c.getId());
		l.setCalendarId(calendarId);
		l.setDirection("IN");
		l.setAction(action);
		l.setResult(result);
		l.setChanged(changed);
		l.setRemoved(removed);
		l.setError(error);
		l.setDurationMs((int) Math.min(Integer.MAX_VALUE, System.currentTimeMillis() - started));
		syncLog.save(l);
	}

	/* ── Helpers ────────────────────────────────────────────────────── */

	CalConnection mine(UserPrincipal p) {
		return connections.findByOrganizationIdAndUserIdAndProvider(p.organizationId(), p.userId(), MS).orElse(null);
	}

	CalConnection requireConnected(UserPrincipal p) {
		CalConnection c = mine(p);
		if (c == null) {
			throw ApiException.conflict("Connect your Microsoft 365 account first.");
		}
		if (!c.isConnected()) {
			throw ApiException.conflict(MicrosoftTokens.RECONNECT_MESSAGE);
		}
		return c;
	}

	private void requireReady(UUID orgId) {
		if (!config.isConfigured()) {
			throw ApiException.conflict("Microsoft 365 calendars aren't set up on the server yet.");
		}
		if (!settings.microsoftEnabled(orgId)) {
			throw ApiException.forbidden("Your practice has turned off Microsoft 365 calendar connections.");
		}
	}

	private static String firstLine(String v) {
		int cut = v.indexOf('\n');
		return (cut > 0 ? v.substring(0, cut) : v).strip();
	}

	private void dropCopiedMail(UUID connectionId) {
		if (mailSync == null || connectionId == null) {
			return;
		}
		com.crm.crm_backend.mail.application.MailSyncService sync = mailSync.getIfAvailable();
		if (sync != null) {
			sync.dropCopiedMail(connectionId);
		}
	}

	static String blankToNull(String v) {
		return v == null || v.isBlank() ? null : v;
	}

	static String cut(String v, int max) {
		return v == null ? null : v.length() > max ? v.substring(0, max) : v;
	}
}
