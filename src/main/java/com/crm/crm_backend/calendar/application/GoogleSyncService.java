package com.crm.crm_backend.calendar.application;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.calendar.application.GoogleClient.GoogleApiException;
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
import com.crm.crm_backend.shared.exception.ApiException;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Google → Utessa sync for one calendar at a time.
 *
 * <p>The first run is a full sync from 90 days back; Google then hands out a sync token and later runs fetch only
 * what changed (Google's recommended incremental sync). A {@code 410 Gone} means the token expired: the calendar
 * is synced in full again and events that no longer exist are removed. Failures back off (2, 4, 8 … 60 minutes).</p>
 *
 * <p>Google calls happen outside database transactions; each page of changes is saved in its own short
 * transaction. The sync token is stored only after the last page, so an interrupted run simply repeats.</p>
 */
@Service
public class GoogleSyncService {

	private static final Logger log = LoggerFactory.getLogger(GoogleSyncService.class);

	/** How far back the first (full) sync reaches, and how long ended events are kept. */
	public static final Duration HISTORY = Duration.ofDays(90);
	private static final int MAX_PAGES = 200;
	private static final int MAX_ATTENDEES = 200;
	private static final int MAX_DESCRIPTION = 20_000;

	private final GoogleTokens tokens;
	private final CalConnectionRepository connections;
	private final CalCalendarRepository calendars;
	private final CalEventRepository events;
	private final CalEventAttendeeRepository attendees;
	private final CalSyncLogRepository syncLog;
	private final TransactionTemplate tx;
	private final MeetingTimeline timeline;
	private final com.crm.crm_backend.projects.infrastructure.PmProjectRepository projects;
	private final ConcurrentHashMap<UUID, ReentrantLock> locks = new ConcurrentHashMap<>();

	public GoogleSyncService(GoogleTokens tokens, CalConnectionRepository connections, CalCalendarRepository calendars,
			CalEventRepository events, CalEventAttendeeRepository attendees, CalSyncLogRepository syncLog,
			PlatformTransactionManager txManager, MeetingTimeline timeline,
			com.crm.crm_backend.projects.infrastructure.PmProjectRepository projects) {
		this.projects = projects;
		this.timeline = timeline;
		this.tokens = tokens;
		this.connections = connections;
		this.calendars = calendars;
		this.events = events;
		this.attendees = attendees;
		this.syncLog = syncLog;
		this.tx = new TransactionTemplate(txManager);
	}

	/** What one calendar's sync did. {@code skipped} = not shown, not connected, or already running. */
	public record Outcome(UUID calendarId, boolean ok, boolean skipped, int changed, int removed, String error) {
		static Outcome skip(UUID id) {
			return new Outcome(id, true, true, 0, 0, null);
		}
	}

	private record Snapshot(UUID calendarId, UUID orgId, UUID connectionId, String providerCalendarId,
			String syncToken, boolean canRead, ZoneId zone) {
	}

	private record Page(int changed, int removed) {
	}

	/** Thrown inside a run when Google says the sync token expired. */
	private static final class TokenGone extends RuntimeException {
		TokenGone() {
			super(null, null, false, false);
		}
	}

	public Outcome syncCalendar(UUID calendarId) {
		ReentrantLock lock = locks.computeIfAbsent(calendarId, k -> new ReentrantLock());
		if (!lock.tryLock()) {
			return Outcome.skip(calendarId);
		}
		try {
			return doSync(calendarId);
		} finally {
			lock.unlock();
		}
	}

	private Outcome doSync(UUID calendarId) {
		Snapshot snap = tx.execute(s -> snapshot(calendarId));
		if (snap == null) {
			return Outcome.skip(calendarId);
		}
		long started = System.currentTimeMillis();
		if (!snap.canRead()) {
			// Busy-only calendars can't list events; there is nothing to copy.
			tx.executeWithoutResult(s -> markOk(calendarId, null));
			return new Outcome(calendarId, true, false, 0, 0, null);
		}
		String action = snap.syncToken() == null ? "FULL" : "INCREMENTAL";
		try {
			Page result;
			try {
				result = run(snap, snap.syncToken());
			} catch (TokenGone gone) {
				action = "RESYNC";
				result = run(snap, null);
			}
			Page done = result;
			String finalAction = action;
			tx.executeWithoutResult(s -> writeLog(snap, finalAction, "OK", done.changed(), done.removed(), null, started));
			return new Outcome(calendarId, true, false, done.changed(), done.removed(), null);
		} catch (GoogleApiException ex) {
			return fail(snap, action, describe(ex), started, rateLimited(ex));
		} catch (ApiException ex) {
			// From GoogleTokens: the grant is gone and the person must reconnect.
			return fail(snap, action, ex.getMessage(), started, false);
		} catch (RuntimeException ex) {
			log.warn("Google sync failed for calendar {}: {}", calendarId, ex.toString());
			return fail(snap, action, "Sync failed: " + ex.getClass().getSimpleName(), started, false);
		}
	}

	private Snapshot snapshot(UUID calendarId) {
		CalCalendar cal = calendars.findById(calendarId).orElse(null);
		if (cal == null || !cal.isShown()) {
			return null;
		}
		CalConnection c = connections.findById(cal.getConnectionId()).orElse(null);
		if (c == null || !c.isConnected()) {
			return null;
		}
		return new Snapshot(cal.getId(), cal.getOrganizationId(), c.getId(), cal.getProviderCalendarId(), cal.getSyncToken(),
				cal.canReadEvents(), zoneOf(cal.getTimeZone(), c.getTimeZone()));
	}

	/** One full or incremental pass. Returns totals; saves the new sync token at the end. */
	private Page run(Snapshot snap, String syncToken) {
		boolean full = syncToken == null;
		Set<String> seen = full ? new HashSet<>() : null;
		int changed = 0;
		int removed = 0;
		String pageToken = null;
		String nextSyncToken = null;
		int pages = 0;
		String base = "/calendars/" + pathSegment(snap.providerCalendarId()) + "/events?singleEvents=true&maxResults=250"
				+ (full ? "&timeMin=" + GoogleClient.enc(Instant.now().minus(HISTORY).toString()) : "&syncToken=" + GoogleClient.enc(syncToken));
		do {
			String path = base + (pageToken == null ? "" : "&pageToken=" + GoogleClient.enc(pageToken));
			JsonNode page;
			try {
				page = tokens.calendarGet(snap.connectionId(), path);
			} catch (GoogleApiException ex) {
				if (ex.status() == 410 && !full) {
					tx.executeWithoutResult(s -> clearToken(snap.calendarId()));
					throw new TokenGone();
				}
				throw ex;
			}
			List<JsonNode> items = new ArrayList<>();
			page.path("items").forEach(items::add);
			Page saved = tx.execute(s -> applyPage(snap, items, seen));
			changed += saved.changed();
			removed += saved.removed();
			pageToken = blankToNull(page.path("nextPageToken").asText(null));
			nextSyncToken = blankToNull(page.path("nextSyncToken").asText(null));
			pages++;
		} while (pageToken != null && pages < MAX_PAGES);

		String token = nextSyncToken;
		int gone = tx.execute(s -> finish(snap, token, seen));
		return new Page(changed, removed + gone);
	}

	private Page applyPage(Snapshot snap, List<JsonNode> items, Set<String> seen) {
		int changed = 0;
		int removed = 0;
		for (JsonNode item : items) {
			String id = item.path("id").asText(null);
			if (id == null) {
				continue;
			}
			if ("cancelled".equals(item.path("status").asText())) {
				// A meeting linked to a patient record that the organizer cancelled in Google: note it on the timeline.
				events.findByCalendarIdAndProviderEventId(snap.calendarId(), id)
						.filter(e -> e.hasCrmLink() && !e.hasLocalChange())
						.ifPresent(timeline::cancelledInGoogle);
				removed += remove(snap.calendarId(), id);
				continue;
			}
			if (seen != null) {
				seen.add(id);
			}
			if (upsert(snap, id, item, false)) {
				changed++;
			}
		}
		return new Page(changed, removed);
	}

	/** Deletes an event, or every stored occurrence when a whole repeating series was deleted. */
	private int remove(UUID calendarId, String providerEventId) {
		int n = 0;
		var one = events.findByCalendarIdAndProviderEventId(calendarId, providerEventId);
		if (one.isPresent()) {
			events.delete(one.get());
			n++;
		}
		List<CalEvent> series = events.findByCalendarIdAndRecurringEventId(calendarId, providerEventId);
		if (!series.isEmpty()) {
			events.deleteAll(series);
			n += series.size();
		}
		return n;
	}

	/**
	 * Saves the event; returns false when Google sent the same version again (same etag) or when a change
	 * made in Utessa is still waiting to reach Google (the local change wins until it is sent).
	 * {@code force} = this is Google's answer to Utessa's own write, so it always replaces the row.
	 */
	private boolean upsert(Snapshot snap, String id, JsonNode item, boolean force) {
		CalEvent e = events.findByCalendarIdAndProviderEventId(snap.calendarId(), id).orElse(null);
		String etag = blankToNull(item.path("etag").asText(null));
		if (!force && e != null && (e.hasLocalChange() || (etag != null && etag.equals(e.getEtag())))) {
			return false;
		}
		boolean isNew = e == null;
		if (isNew) {
			e = new CalEvent();
			e.setOrganizationId(snap.orgId());
			e.setConnectionId(snap.connectionId());
			e.setCalendarId(snap.calendarId());
			e.setProviderEventId(id);
		}
		ZoneId zone = zoneOrDefault(item.path("start").path("timeZone").asText(null), snap.zone());
		JsonNode start = item.path("start");
		JsonNode end = item.path("end");
		if (start.hasNonNull("date")) {
			LocalDate sd = LocalDate.parse(start.path("date").asText());
			LocalDate ed = end.hasNonNull("date") ? LocalDate.parse(end.path("date").asText()) : sd.plusDays(1);
			if (!ed.isAfter(sd)) {
				ed = sd.plusDays(1);
			}
			e.setAllDay(true);
			e.setStartDate(sd);
			e.setEndDate(ed);
			e.setStartsAt(sd.atStartOfDay(zone).toInstant());
			e.setEndsAt(ed.atStartOfDay(zone).toInstant());
		} else {
			Instant s = parseInstant(start.path("dateTime").asText(null));
			Instant en = parseInstant(end.path("dateTime").asText(null));
			if (s == null) {
				return false;
			}
			e.setAllDay(false);
			e.setStartDate(null);
			e.setEndDate(null);
			e.setStartsAt(s);
			e.setEndsAt(en == null || en.isBefore(s) ? s : en);
		}
		e.setTimeZone(zone.getId());
		e.setTitle(cut(blankToNull(item.path("summary").asText(null)), 500));
		e.setDescription(cut(blankToNull(item.path("description").asText(null)), MAX_DESCRIPTION));
		e.setLocation(cut(blankToNull(item.path("location").asText(null)), 1000));
		e.setStatus(item.path("status").asText("confirmed"));
		e.setVisibility(blankToNull(item.path("visibility").asText(null)));
		e.setTransparency(blankToNull(item.path("transparency").asText(null)));
		e.setIcalUid(cut(blankToNull(item.path("iCalUID").asText(null)), 1024));
		e.setRecurringEventId(cut(blankToNull(item.path("recurringEventId").asText(null)), 1024));
		JsonNode original = item.path("originalStartTime");
		e.setOriginalStartAt(original.hasNonNull("dateTime") ? parseInstant(original.path("dateTime").asText())
				: original.hasNonNull("date") ? LocalDate.parse(original.path("date").asText()).atStartOfDay(zone).toInstant() : null);
		JsonNode organizer = item.path("organizer");
		e.setOrganizerEmail(cut(blankToNull(organizer.path("email").asText(null)), 320));
		e.setOrganizerName(cut(blankToNull(organizer.path("displayName").asText(null)), 255));
		e.setOrganizerSelf(organizer.path("self").asBoolean(false));
		e.setHtmlLink(cut(blankToNull(item.path("htmlLink").asText(null)), 2000));
		e.setMeetUrl(cut(meetUrl(item), 500));
		// A Zoom link in the invite (added by Utessa or by the Zoom add-on): shown as the meeting's Join link.
		e.setZoomUrl(cut(ZoomLinks.find(item.path("location").asText(null), item.path("description").asText(null)), 500));
		e.setConferenceId(cut(blankToNull(item.path("conferenceData").path("conferenceId").asText(null)), 255));
		e.setEtag(etag);
		e.setGuestsCanModify(item.path("guestsCanModify").asBoolean(false));
		// Team meeting type set in Utessa (phase 6): only on the organizer's copy, and on every occurrence of a series.
		JsonNode priv = item.path("extendedProperties").path("private");
		if (priv.has("utessaKind")) {
			String kind = blankToNull(priv.path("utessaKind").asText(null));
			e.setMeetingKind(TeamMeetingService.isKind(kind) ? kind : null);
		}
		if (priv.has("utessaProject")) {
			try {
				String project = blankToNull(priv.path("utessaProject").asText(null));
				UUID pid = project == null || e.getMeetingKind() == null ? null : UUID.fromString(project);
				// The project may have been deleted since (only a link: the meeting stays).
				e.setProjectId(pid != null && projects.findByIdAndOrganizationId(pid, snap.orgId()).isPresent() ? pid : null);
			} catch (IllegalArgumentException ex) {
				e.setProjectId(null);
			}
		}
		JsonNode reminders = item.path("reminders");
		JsonNode popup = null;
		for (JsonNode o : reminders.path("overrides")) {
			if ("popup".equals(o.path("method").asText())) {
				popup = o;
				break;
			}
		}
		e.setReminderMinutes(reminders.path("useDefault").asBoolean(true) || popup == null ? null : popup.path("minutes").asInt());
		String createStatus = item.path("conferenceData").path("createRequest").path("status").path("statusCode").asText("");
		if (e.getMeetUrl() != null) {
			e.setMeetWanted(true);
			e.setMeetStatus(CalEvent.MEET_READY);
		} else if ("pending".equals(createStatus)) {
			e.setMeetWanted(true);
			e.setMeetStatus(CalEvent.MEET_PENDING);
		} else if ("failure".equals(createStatus)) {
			e.setMeetStatus(CalEvent.MEET_FAILED);
		} else if (!e.isMeetWanted() || !force) {
			// No Meet on Google's copy (and nothing asked for): there is no link.
			e.setMeetWanted(false);
			e.setMeetStatus(CalEvent.MEET_NONE);
		}
		e.setProviderUpdatedAt(parseInstant(item.path("updated").asText(null)));

		String mine = null;
		List<CalEventAttendee> guests = new ArrayList<>();
		for (JsonNode a : item.path("attendees")) {
			if (guests.size() >= MAX_ATTENDEES) {
				break;
			}
			CalEventAttendee g = new CalEventAttendee();
			g.setOrganizationId(snap.orgId());
			g.setEmail(cut(blankToNull(a.path("email").asText(null)), 320));
			g.setDisplayName(cut(blankToNull(a.path("displayName").asText(null)), 255));
			g.setResponseStatus(blankToNull(a.path("responseStatus").asText(null)));
			g.setOptional(a.path("optional").asBoolean(false));
			g.setOrganizer(a.path("organizer").asBoolean(false));
			g.setSelf(a.path("self").asBoolean(false));
			g.setResource(a.path("resource").asBoolean(false));
			if (g.isSelf()) {
				mine = g.getResponseStatus();
			}
			guests.add(g);
		}
		e.setMyResponse(mine);
		CalEvent saved = events.save(e);
		if (!isNew) {
			attendees.deleteByEventId(saved.getId());
		}
		guests.forEach(g -> g.setEventId(saved.getId()));
		attendees.saveAll(guests);
		return true;
	}

	/**
	 * Stores Google's answer to a write made from Utessa (insert / patch / get) and marks the row as in step.
	 * Returns the stored row's id, or null when the calendar is no longer shown or connected.
	 */
	public UUID applyWriteResult(UUID calendarId, JsonNode item) {
		return tx.execute(s -> {
			Snapshot snap = snapshot(calendarId);
			String id = item.path("id").asText(null);
			if (snap == null || id == null) {
				return null;
			}
			if ("cancelled".equals(item.path("status").asText())) {
				remove(calendarId, id);
				return null;
			}
			upsert(snap, id, item, true);
			CalEvent e = events.findByCalendarIdAndProviderEventId(calendarId, id).orElse(null);
			if (e == null) {
				return null;
			}
			e.setWriteStatus(CalEvent.WRITE_NONE);
			e.setWriteAction(null);
			e.setWriteScope(null);
			e.setWriteAttempts(0);
			e.setNextWriteAt(null);
			e.setWriteError(null);
			events.save(e);
			return e.getId();
		});
	}

	private int finish(Snapshot snap, String nextSyncToken, Set<String> seen) {
		int gone = 0;
		if (seen != null) {
			// Full sync: whatever Google no longer lists is gone (deleted, or older than the history window).
			List<UUID> stale = new ArrayList<>();
			for (Object[] row : events.findIdAndProviderIdByCalendarId(snap.calendarId())) {
				if (!seen.contains((String) row[1])) {
					stale.add((UUID) row[0]);
				}
			}
			if (!stale.isEmpty()) {
				gone = events.deleteByIds(stale);
			}
		}
		markOk(snap.calendarId(), nextSyncToken);
		return gone;
	}

	private void markOk(UUID calendarId, String nextSyncToken) {
		calendars.findById(calendarId).ifPresent(cal -> {
			if (nextSyncToken != null) {
				cal.setSyncToken(nextSyncToken);
			}
			cal.setSyncStatus("OK");
			cal.setLastSyncedAt(Instant.now());
			cal.setLastSyncError(null);
			cal.setSyncFailures(0);
			cal.setNextSyncAfter(null);
			calendars.save(cal);
		});
	}

	private void clearToken(UUID calendarId) {
		calendars.findById(calendarId).ifPresent(cal -> {
			cal.setSyncToken(null);
			calendars.save(cal);
		});
	}

	/** Google's "slow down" answers. */
	static boolean rateLimited(GoogleApiException ex) {
		return ex.status() == 429 || (ex.status() == 403
				&& ("rateLimitExceeded".equals(ex.reason()) || "userRateLimitExceeded".equals(ex.reason())));
	}

	private Outcome fail(Snapshot snap, String action, String error, long started, boolean rateLimited) {
		String message = cut(error, 500);
		tx.executeWithoutResult(s -> {
			calendars.findById(snap.calendarId()).ifPresent(cal -> {
				int failures = cal.getSyncFailures() + 1;
				cal.setSyncFailures(failures);
				cal.setSyncStatus("ERROR");
				cal.setLastSyncError(message);
				long minutes = Math.min(60, 1L << Math.min(failures, 6));
				// When Google asks Utessa to slow down, wait at least 15 minutes.
				cal.setNextSyncAfter(Instant.now().plus(Duration.ofMinutes(rateLimited ? Math.max(15, minutes) : minutes)));
				calendars.save(cal);
			});
			writeLog(snap, action, "FAILED", 0, 0, message, started);
		});
		return new Outcome(snap.calendarId(), false, false, 0, 0, message);
	}

	private void writeLog(Snapshot snap, String action, String result, int changed, int removed, String error, long started) {
		CalSyncLog l = new CalSyncLog();
		l.setOrganizationId(snap.orgId());
		l.setConnectionId(snap.connectionId());
		l.setCalendarId(snap.calendarId());
		l.setDirection("IN");
		l.setAction(action);
		l.setResult(result);
		l.setChanged(changed);
		l.setRemoved(removed);
		l.setError(error);
		l.setDurationMs((int) Math.min(Integer.MAX_VALUE, System.currentTimeMillis() - started));
		syncLog.save(l);
	}

	/** Plain-words errors; rate limits get their own message. */
	private static String describe(GoogleApiException ex) {
		if (ex.status() == 429 || "rateLimitExceeded".equals(ex.reason()) || "userRateLimitExceeded".equals(ex.reason())) {
			return "Google asked Utessa to slow down. It will try again shortly.";
		}
		if (ex.status() == 404) {
			return "This calendar is no longer available in Google.";
		}
		if (ex.status() == 403) {
			return "Google refused access to this calendar: " + ex.getMessage();
		}
		return "Google sync failed: " + ex.getMessage();
	}

	static String meetUrl(JsonNode item) {
		String hangout = blankToNull(item.path("hangoutLink").asText(null));
		if (hangout != null) {
			return hangout;
		}
		for (JsonNode ep : item.path("conferenceData").path("entryPoints")) {
			if ("video".equals(ep.path("entryPointType").asText())) {
				return blankToNull(ep.path("uri").asText(null));
			}
		}
		return null;
	}

	/** Calendar ids contain @ and # and must be escaped as one path segment. */
	static String pathSegment(String calendarId) {
		return GoogleClient.enc(calendarId).replace("+", "%20");
	}

	static ZoneId zoneOf(String... candidates) {
		for (String c : candidates) {
			if (c != null && !c.isBlank()) {
				try {
					return ZoneId.of(c);
				} catch (Exception ignored) {
					// try the next one
				}
			}
		}
		return ZoneOffset.UTC;
	}

	private static ZoneId zoneOrDefault(String tz, ZoneId fallback) {
		if (tz == null || tz.isBlank()) {
			return fallback;
		}
		try {
			return ZoneId.of(tz);
		} catch (Exception ex) {
			return fallback;
		}
	}

	static Instant parseInstant(String value) {
		if (value == null || value.isBlank()) {
			return null;
		}
		try {
			return OffsetDateTime.parse(value).toInstant();
		} catch (DateTimeParseException ex) {
			try {
				return Instant.parse(value);
			} catch (DateTimeParseException ignored) {
				return null;
			}
		}
	}

	private static String blankToNull(String v) {
		return v == null || v.isBlank() ? null : v;
	}

	private static String cut(String v, int max) {
		return v == null || v.length() <= max ? v : v.substring(0, max);
	}
}
