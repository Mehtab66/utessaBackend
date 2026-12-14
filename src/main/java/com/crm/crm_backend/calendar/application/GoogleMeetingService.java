package com.crm.crm_backend.calendar.application;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.calendar.api.CalendarDtos.AttendeeInput;
import com.crm.crm_backend.calendar.api.CalendarDtos.Busy;
import com.crm.crm_backend.calendar.api.CalendarDtos.EventDetail;
import com.crm.crm_backend.calendar.api.CalendarDtos.FreeBusyRequest;
import com.crm.crm_backend.calendar.api.CalendarDtos.MeetingRequest;
import com.crm.crm_backend.calendar.api.CalendarDtos.PersonBusy;
import com.crm.crm_backend.calendar.api.CalendarDtos.RepeatInput;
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
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Meetings made and changed from Utessa (Utessa → Google), with Google Meet links.
 *
 * <p>The event row holds the wanted state. Each change is sent to Google at once; when Google can't be reached
 * the row stays PENDING and {@link GoogleWriteJob} retries (1 min, 5 min, 30 min, 2 h, then FAILED with Retry).
 * A Utessa meeting's Google id is fixed (its UUID without dashes) and a Meet request id is fixed per attempt, so a
 * retry can never make a second event or a second Meet room. Edits carry the stored etag ({@code If-Match}): when
 * the meeting changed in Google meanwhile, Google's version is loaded and nothing is overwritten.</p>
 *
 * <p>Only the signed-in person's own connection is used. Free/busy uses that person's own token, so Google decides
 * whose busy times may be seen, and returns busy blocks only.</p>
 */
@Service
public class GoogleMeetingService {

	private static final Logger log = LoggerFactory.getLogger(GoogleMeetingService.class);
	private static final ObjectMapper JSON = new ObjectMapper();
	private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
	private static final int MAX_GUESTS = 100;
	private static final Duration[] BACKOFF = { Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(30), Duration.ofHours(2) };
	private static final DateTimeFormatter UNTIL_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
	private static final DateTimeFormatter UNTIL_UTC = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");

	public static final String CONFLICT_MESSAGE = "This meeting was changed in Google Calendar. The latest version is now shown; make your change again.";

	private final GoogleTokens tokens;
	private final GoogleSyncService sync;
	private final CalendarEventService eventsView;
	private final CalendarAudit audit;
	private final CalConnectionRepository connections;
	private final CalCalendarRepository calendars;
	private final CalEventRepository events;
	private final CalEventAttendeeRepository attendees;
	private final CalSyncLogRepository syncLog;
	private final MembershipRepository memberships;
	private final UserRepository users;
	private final TransactionTemplate tx;

	public GoogleMeetingService(GoogleTokens tokens, GoogleSyncService sync, CalendarEventService eventsView,
			CalendarAudit audit, CalConnectionRepository connections, CalCalendarRepository calendars,
			CalEventRepository events, CalEventAttendeeRepository attendees, CalSyncLogRepository syncLog,
			MembershipRepository memberships, UserRepository users, PlatformTransactionManager txManager,
			MeetingLinkService linkService, MeetingTimeline timeline, TeamMeetingService teamMeetings) {
		this.teamMeetings = teamMeetings;
		this.linkService = linkService;
		this.timeline = timeline;
		this.tokens = tokens;
		this.sync = sync;
		this.eventsView = eventsView;
		this.audit = audit;
		this.connections = connections;
		this.calendars = calendars;
		this.events = events;
		this.attendees = attendees;
		this.syncLog = syncLog;
		this.memberships = memberships;
		this.users = users;
		this.tx = new TransactionTemplate(txManager);
	}

	private final MeetingLinkService linkService;
	private final MeetingTimeline timeline;
	private final TeamMeetingService teamMeetings;
	/** Phase 7: checks "AI notes" on a meeting and keeps the patient's transcription consent. Set by MeetingNotesService. */
	private AiNotesRule aiNotesRule = AiNotesRule.NONE;

	/** Phase 7 hook: checks a meeting's AI notes request when it is saved. */
	public interface AiNotesRule {
		AiNotesRule NONE = (p, c, e, r, links) -> {
			if (Boolean.TRUE.equals(r.aiNotes())) {
				throw ApiException.badRequest("AI meeting notes are not turned on for your practice.");
			}
		};

		/** Throws when the request is not allowed; otherwise sets the AI notes fields on the row. */
		void apply(UserPrincipal p, CalConnection c, CalEvent e, MeetingRequest r, boolean crmLinked);
	}

	public void setAiNotesRule(AiNotesRule rule) {
		this.aiNotesRule = rule == null ? AiNotesRule.NONE : rule;
	}

	/** What one send to Google did. */
	enum Kind { DONE, QUEUED, FAILED, REJECTED, CONFLICT }

	record Outcome(Kind kind, String message, UUID eventId) {
	}

	/** Checked meeting values, ready to store. */
	private record Wanted(String title, String description, String location, boolean allDay, Instant startsAt,
			Instant endsAt, LocalDate startDate, LocalDate endDateExclusive, String timeZone,
			List<AttendeeInput> guests, boolean meet, boolean notifyGuests, String rrule, Integer reminder) {
	}

	/* ── Create ─────────────────────────────────────────────────────────── */

	public EventDetail create(UserPrincipal p, MeetingRequest r) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = connected(p);
		CalCalendar cal = writableCalendar(c, r.calendarId());
		Wanted w = validate(r, c, true);
		MeetingLinkService.Resolved links = linkService.resolve(p, c, r.links(), null, w.meet());
		if (links.any() && w.rrule() != null) {
			throw ApiException.badRequest("Repeating meetings can't be linked to patient records. Make a single meeting instead.");
		}
		String invite = links.any() ? linkService.checkPatientInvite(links, w.guests(), Boolean.TRUE.equals(r.patientAgreedToEmail())) : null;
		TeamMeetingService.Kind kind = teamMeetings.check(p, r.kind(), r.projectId(), w.guests(), links.any(), w.rrule() != null, null);
		Wanted g = forGoogle(w, links);
		UUID id = UUID.randomUUID();
		tx.executeWithoutResult(s -> {
			CalEvent e = new CalEvent();
			e.setId(id);
			e.setOrganizationId(p.organizationId());
			e.setConnectionId(c.getId());
			e.setCalendarId(cal.getId());
			e.setProviderEventId(CalEvent.googleIdFor(id));
			e.setOrigin(CalEvent.ORIGIN_UTESSA);
			e.setStatus("confirmed");
			e.setOrganizerEmail(c.getAccountEmail());
			e.setOrganizerName(c.getAccountName());
			e.setOrganizerSelf(true);
			e.setCreatedByUserId(p.userId());
			apply(e, g);
			setLinks(e, links, w, invite);
			e.setMeetingKind(kind.kind());
			e.setProjectId(kind.projectId());
			aiNotesRule.apply(p, c, e, r, links.any());
			e.setRecurrence(w.rrule());
			if (w.meet()) {
				e.setMeetWanted(true);
				e.setMeetStatus(CalEvent.MEET_PENDING);
				e.setMeetVersion(1);
			}
			markPending(e, CalEvent.ACTION_CREATE, null);
			events.save(e);
			replaceGuests(e, w.guests(), c.getAccountEmail());
		});
		Outcome o = send(id, false);
		if (o.kind() == Kind.REJECTED) {
			// Google refused it (e.g. a bad guest address): nothing was made there, so nothing is kept here.
			tx.executeWithoutResult(s -> deleteLocal(id));
			throw ApiException.badRequest(o.message());
		}
		auditGuests(p, CalendarAudit.MEETING_CREATED, w.guests(), w.notifyGuests());
		if (links.any()) {
			timeline.booked(p, id, invite);
		}
		return detailAfter(p, id);
	}

	/* ── Change ─────────────────────────────────────────────────────────── */

	/**
	 * Changes a meeting. {@code scope} ONE = this event (or a single meeting); ALL = every event of its repeating
	 * series (title, details, guests, Meet, reminder, and the time shifted by the same amount).
	 */
	public EventDetail update(UserPrincipal p, UUID eventId, String scope, MeetingRequest r) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = connected(p);
		CalEvent e = editable(p, c, eventId);
		requireCanSeeLinks(p, e);
		Wanted w = validate(r, c, false);
		MeetingLinkService.Resolved links = linkService.resolve(p, c, r.links(), e, w.meet());
		String invite = links.any() ? linkService.checkPatientInvite(links, w.guests(), Boolean.TRUE.equals(r.patientAgreedToEmail())) : null;
		TeamMeetingService.Kind kind = teamMeetings.check(p, r.kind(), r.projectId(), w.guests(), links.any(),
				e.getRecurringEventId() != null || e.getRecurrence() != null, e);
		Wanted g = forGoogle(w, links);
		Instant startedAt = e.getStartsAt();
		if (CalEvent.SCOPE_ALL.equals(scope) && e.getRecurringEventId() != null) {
			return updateSeries(p, c, e, g);
		}
		tx.executeWithoutResult(s -> {
			CalEvent row = events.findById(eventId).orElseThrow();
			String plainNow = CalendarEventService.plainText(row.getDescription());
			// Keep Google's formatted description when the text was not changed.
			if (Objects.equals(blankToNull(g.description()), blankToNull(plainNow))) {
				apply(row, new Wanted(g.title(), row.getDescription(), g.location(), g.allDay(), g.startsAt(), g.endsAt(),
						g.startDate(), g.endDateExclusive(), g.timeZone(), g.guests(), g.meet(), g.notifyGuests(), null, g.reminder()));
			} else {
				apply(row, g);
			}
			setLinks(row, links, w, invite);
			row.setMeetingKind(kind.kind());
			row.setProjectId(kind.projectId());
			aiNotesRule.apply(p, c, row, r, links.any());
			if (w.meet() && !row.isMeetWanted()) {
				row.setMeetVersion(row.getMeetVersion() + 1);
				row.setMeetStatus(CalEvent.MEET_PENDING);
			}
			row.setMeetWanted(w.meet());
			if (!w.meet()) {
				row.setMeetStatus(row.getMeetUrl() == null ? CalEvent.MEET_NONE : row.getMeetStatus());
			}
			// Not in Google yet? It stays a create.
			markPending(row, CalEvent.ACTION_CREATE.equals(row.getWriteAction()) ? CalEvent.ACTION_CREATE : CalEvent.ACTION_UPDATE, null);
			events.save(row);
			replaceGuests(row, w.guests(), c.getAccountEmail());
		});
		Outcome o = send(eventId, false);
		if (o.kind() == Kind.CONFLICT) {
			throw ApiException.conflict(CONFLICT_MESSAGE);
		}
		if (o.kind() == Kind.REJECTED) {
			throw ApiException.badRequest(o.message());
		}
		auditGuests(p, CalendarAudit.MEETING_UPDATED, w.guests(), w.notifyGuests());
		if (links.any()) {
			timeline.changed(p, eventId, !Objects.equals(startedAt, w.startsAt()));
		}
		return detailAfter(p, eventId);
	}

	/** Whole series: patches Google's series (master) event directly, then re-syncs the calendar. */
	private EventDetail updateSeries(UserPrincipal p, CalConnection c, CalEvent instance, Wanted w) {
		CalCalendar cal = calendars.findById(instance.getCalendarId()).orElseThrow();
		String path = eventPath(cal, instance.getRecurringEventId());
		JsonNode master;
		try {
			master = tokens.calendarGet(c.getId(), path);
		} catch (GoogleApiException ex) {
			throw ApiException.badRequest(plain(ex));
		}
		ObjectNode body = JSON.createObjectNode();
		body.put("summary", w.title());
		if (!Objects.equals(blankToNull(w.description()), blankToNull(CalendarEventService.plainText(master.path("description").asText(null))))) {
			body.put("description", w.description() == null ? "" : w.description());
		}
		body.put("location", w.location() == null ? "" : w.location());
		// Same shift for the whole series: the change made to this event's start and end.
		Duration startShift = Duration.between(instance.getStartsAt(), w.startsAt());
		Duration endShift = Duration.between(instance.getEndsAt(), w.endsAt());
		if (!startShift.isZero() || !endShift.isZero()) {
			body.set("start", shifted(master.path("start"), startShift));
			body.set("end", shifted(master.path("end"), endShift));
		}
		body.set("attendees", guestsJson(mergeGuests(master.path("attendees"), w.guests(), c.getAccountEmail())));
		body.set("reminders", remindersJson(w.reminder()));
		boolean hasMeet = master.hasNonNull("hangoutLink") || master.has("conferenceData");
		if (w.meet() && !hasMeet) {
			body.set("conferenceData", meetRequest(CalEvent.googleIdFor(UUID.randomUUID()) + "-series"));
		} else if (!w.meet() && hasMeet) {
			body.putNull("conferenceData");
		}
		long started = System.currentTimeMillis();
		try {
			tokens.calendarSend(c.getId(), "PATCH", path + "?conferenceDataVersion=1&sendUpdates=" + (w.notifyGuests() ? "all" : "none"),
					body, master.path("etag").asText(null));
		} catch (GoogleApiException ex) {
			if (ex.status() == 412) {
				sync.syncCalendar(cal.getId());
				throw ApiException.conflict(CONFLICT_MESSAGE);
			}
			writeLog(instance, "UPDATE_SERIES", "FAILED", plain(ex), started);
			throw ApiException.badRequest(transientError(ex) ? "Google could not be reached. Try again in a moment." : plain(ex));
		}
		writeLog(instance, "UPDATE_SERIES", "OK", null, started);
		sync.syncCalendar(cal.getId());
		auditGuests(p, CalendarAudit.MEETING_UPDATED, w.guests(), w.notifyGuests());
		return events.findById(instance.getId()).isPresent() ? eventsView.detail(p, instance.getId()) : null;
	}

	/* ── Cancel ─────────────────────────────────────────────────────────── */

	/** Cancels (deletes) a meeting in Google; ALL = the whole repeating series. */
	public void delete(UserPrincipal p, UUID eventId, String scope, boolean notify) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = connected(p);
		CalEvent e = editable(p, c, eventId);
		requireCanSeeLinks(p, e);
		if (CalEvent.ACTION_CREATE.equals(e.getWriteAction())) {
			// Never reached Google: only the local copy exists.
			MeetingTimeline.Snapshot unsent = e.hasCrmLink() ? timeline.snapshot(e) : null;
			tx.executeWithoutResult(s -> deleteLocal(eventId));
			if (unsent != null) {
				timeline.cancelled(p, unsent, "Cancelled before it reached Google");
			}
			return;
		}
		boolean series = CalEvent.SCOPE_ALL.equals(scope) && e.getRecurringEventId() != null;
		// Taken now: a successful cancel deletes the meeting.
		MeetingTimeline.Snapshot linked = e.hasCrmLink() ? timeline.snapshot(e) : null;
		// Read the guests now: a successful cancel deletes them.
		List<AttendeeInput> guests = attendees.findByEventIdOrderByOrganizerDescDisplayNameAsc(eventId).stream()
				.filter(a -> !a.isSelf() && !a.isResource() && a.getEmail() != null)
				.map(a -> new AttendeeInput(a.getEmail(), false)).toList();
		tx.executeWithoutResult(s -> {
			CalEvent row = events.findById(eventId).orElseThrow();
			row.setNotifyAttendees(notify);
			markPending(row, CalEvent.ACTION_DELETE, series ? CalEvent.SCOPE_ALL : CalEvent.SCOPE_ONE);
			events.save(row);
		});
		Outcome o = send(eventId, false);
		if (o.kind() == Kind.REJECTED) {
			tx.executeWithoutResult(s -> events.findById(eventId).ifPresent(row -> {
				clearWrite(row);
				events.save(row);
			}));
			throw ApiException.badRequest(o.message());
		}
		auditGuests(p, CalendarAudit.MEETING_CANCELLED, guests, notify);
		if (linked != null) {
			timeline.cancelled(p, linked, "Cancelled in Utessa");
		}
	}

	/** Tries a failed change again, or asks Google again for a Meet link that failed. */
	public EventDetail retry(UserPrincipal p, UUID eventId) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = connected(p);
		CalEvent e = editable(p, c, eventId);
		boolean failedWrite = CalEvent.WRITE_FAILED.equals(e.getWriteStatus());
		boolean failedMeet = !e.hasLocalChange() && CalEvent.MEET_FAILED.equals(e.getMeetStatus());
		if (!failedWrite && !failedMeet) {
			throw ApiException.badRequest("There is nothing to retry for this meeting.");
		}
		tx.executeWithoutResult(s -> {
			CalEvent row = events.findById(eventId).orElseThrow();
			if (failedMeet) {
				row.setMeetWanted(true);
				row.setMeetVersion(row.getMeetVersion() + 1);
				row.setMeetStatus(CalEvent.MEET_PENDING);
				markPending(row, CalEvent.ACTION_UPDATE, null);
			} else {
				markPending(row, row.getWriteAction(), row.getWriteScope());
			}
			events.save(row);
		});
		Outcome o = send(eventId, false);
		if (o.kind() == Kind.CONFLICT) {
			throw ApiException.conflict(CONFLICT_MESSAGE);
		}
		if (o.kind() == Kind.REJECTED) {
			throw ApiException.badRequest(o.message());
		}
		return events.findById(eventId).isPresent() ? eventsView.detail(p, eventId) : null;
	}

	/* ── Free / busy ────────────────────────────────────────────────────── */

	/** Busy times (no titles) for members of the person's own practice, read with the person's own Google access. */
	public List<PersonBusy> freeBusy(UserPrincipal p, FreeBusyRequest r) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = connected(p);
		if (r.from() == null || r.to() == null || !r.to().isAfter(r.from())) {
			throw ApiException.badRequest("Give a time range: from must be before to.");
		}
		if (Duration.between(r.from(), r.to()).compareTo(Duration.ofDays(14)) > 0) {
			throw ApiException.badRequest("Ask for at most 14 days at a time.");
		}
		List<UUID> ids = r.userIds() == null ? List.of() : r.userIds().stream().filter(Objects::nonNull).distinct().limit(20).toList();
		Map<UUID, String> emails = new LinkedHashMap<>();
		Map<UUID, String> names = new HashMap<>();
		for (UUID userId : ids) {
			if (memberships.findByUserIdAndOrganizationId(userId, p.organizationId()).isEmpty()) {
				continue; // never look up people outside the practice
			}
			User u = users.findById(userId).orElse(null);
			if (u == null) {
				continue;
			}
			names.put(userId, u.getFullName());
			// Their Google address when they connected one, otherwise their Utessa login email.
			String email = connections.findByOrganizationIdAndUserIdAndProvider(p.organizationId(), userId, CalConnection.PROVIDER_GOOGLE)
					.map(CalConnection::getAccountEmail).filter(Objects::nonNull).orElse(u.getEmail());
			emails.put(userId, userId.equals(p.userId()) ? "primary" : email);
		}
		if (emails.isEmpty()) {
			return List.of();
		}
		ObjectNode body = JSON.createObjectNode();
		body.put("timeMin", r.from().toString());
		body.put("timeMax", r.to().toString());
		ArrayNode items = body.putArray("items");
		emails.values().stream().distinct().forEach(e -> items.addObject().put("id", e));
		JsonNode res;
		try {
			res = tokens.calendarSend(c.getId(), "POST", "/freeBusy", body, null);
		} catch (GoogleApiException ex) {
			throw ApiException.badRequest(plain(ex));
		}
		List<PersonBusy> out = new ArrayList<>();
		emails.forEach((userId, email) -> {
			JsonNode cal = res.path("calendars").path(email);
			List<Busy> busy = new ArrayList<>();
			cal.path("busy").forEach(b -> {
				Instant s = GoogleSyncService.parseInstant(b.path("start").asText(null));
				Instant en = GoogleSyncService.parseInstant(b.path("end").asText(null));
				if (s != null && en != null) {
					busy.add(new Busy(s, en));
				}
			});
			String note = null;
			if (cal.path("errors").size() > 0 || cal.isMissingNode()) {
				note = "Google does not share this person’s busy times with you.";
			}
			out.add(new PersonBusy(userId, names.get(userId), "primary".equals(email) ? c.getAccountEmail() : email, busy, note));
		});
		return out;
	}

	/* ── Sending to Google (also used by the retry job) ─────────────────── */

	/** What to send for one row, read inside a transaction. */
	private record Plan(UUID eventId, UUID calendarId, UUID connectionId, String action, String method, String path,
			ObjectNode body, String ifMatch, boolean recurringCreate) {
	}

	/** Sends the row's waiting change to Google. {@code fromJob}: failures are kept on the row instead of thrown. */
	Outcome send(UUID eventId, boolean fromJob) {
		Plan plan = tx.execute(s -> plan(eventId));
		if (plan == null) {
			return new Outcome(Kind.DONE, null, eventId);
		}
		long started = System.currentTimeMillis();
		try {
			JsonNode res = null;
			try {
				res = tokens.calendarSend(plan.connectionId(), plan.method(), plan.path(), plan.body(), plan.ifMatch());
			} catch (GoogleApiException ex) {
				if (CalEvent.ACTION_CREATE.equals(plan.action()) && ex.status() == 409) {
					// Already made by an earlier try (fixed id): use Google's copy.
					res = tokens.calendarGet(plan.connectionId(), eventPathFor(plan));
				} else if (CalEvent.ACTION_DELETE.equals(plan.action()) && (ex.status() == 404 || ex.status() == 410)) {
					res = null; // already gone
				} else {
					throw ex;
				}
			}
			if (CalEvent.ACTION_DELETE.equals(plan.action())) {
				tx.executeWithoutResult(s -> deleteAfterCancel(eventId));
			} else if (plan.recurringCreate()) {
				// Google expands the series; its copies arrive with the next sync.
				tx.executeWithoutResult(s -> deleteLocal(eventId));
				sync.syncCalendar(plan.calendarId());
			} else if (res != null) {
				sync.applyWriteResult(plan.calendarId(), res);
			}
			log(plan, "OK", null, started);
			return new Outcome(Kind.DONE, null, eventId);
		} catch (GoogleApiException ex) {
			if (ex.status() == 412) {
				reloadFromGoogle(plan, fromJob);
				log(plan, "CONFLICT", "Changed in Google", started);
				return new Outcome(Kind.CONFLICT, CONFLICT_MESSAGE, eventId);
			}
			if (transientError(ex)) {
				return later(plan, plain(ex), started);
			}
			String message = "Google refused the change: " + plain(ex);
			log(plan, "FAILED", message, started);
			if (fromJob) {
				tx.executeWithoutResult(s -> events.findById(eventId).ifPresent(row -> {
					row.setWriteStatus(CalEvent.WRITE_FAILED);
					row.setWriteError(cut(message, 500));
					row.setNextWriteAt(null);
					events.save(row);
				}));
				return new Outcome(Kind.FAILED, message, eventId);
			}
			if (CalEvent.ACTION_UPDATE.equals(plan.action())) {
				reloadFromGoogle(plan, false); // put back Google's version
			}
			return new Outcome(Kind.REJECTED, message, eventId);
		} catch (ApiException ex) {
			// The Google sign-in needs attention (reconnect); keep the change and try later.
			return later(plan, ex.getMessage(), started);
		} catch (RuntimeException ex) {
			log.warn("Google write failed for event {}: {}", eventId, ex.toString());
			return later(plan, "Google could not be reached.", started);
		}
	}

	private Plan plan(UUID eventId) {
		CalEvent e = events.findById(eventId).orElse(null);
		if (e == null || !CalEvent.WRITE_PENDING.equals(e.getWriteStatus())) {
			return null;
		}
		CalCalendar cal = calendars.findById(e.getCalendarId()).orElse(null);
		CalConnection c = connections.findById(e.getConnectionId()).orElse(null);
		if (cal == null || c == null) {
			return null;
		}
		String send = "sendUpdates=" + (e.isNotifyAttendees() ? "all" : "none");
		String calPath = "/calendars/" + GoogleSyncService.pathSegment(cal.getProviderCalendarId()) + "/events";
		return switch (e.getWriteAction()) {
			case CalEvent.ACTION_CREATE -> new Plan(eventId, cal.getId(), c.getId(), e.getWriteAction(), "POST",
					calPath + "?conferenceDataVersion=1&" + send, eventJson(e, true), null, e.getRecurrence() != null);
			case CalEvent.ACTION_UPDATE -> new Plan(eventId, cal.getId(), c.getId(), e.getWriteAction(), "PATCH",
					calPath + "/" + GoogleClient.enc(e.getProviderEventId()) + "?conferenceDataVersion=1&" + send,
					eventJson(e, false), e.getEtag(), false);
			case CalEvent.ACTION_DELETE -> new Plan(eventId, cal.getId(), c.getId(), e.getWriteAction(), "DELETE",
					calPath + "/" + GoogleClient.enc(CalEvent.SCOPE_ALL.equals(e.getWriteScope()) && e.getRecurringEventId() != null
							? e.getRecurringEventId() : e.getProviderEventId()) + "?" + send,
					null, null, false);
			default -> null;
		};
	}

	private String eventPathFor(Plan plan) {
		return tx.execute(s -> {
			CalEvent e = events.findById(plan.eventId()).orElseThrow();
			CalCalendar cal = calendars.findById(e.getCalendarId()).orElseThrow();
			return eventPath(cal, e.getProviderEventId());
		});
	}

	/** Google's body for the row's wanted state. */
	private ObjectNode eventJson(CalEvent e, boolean create) {
		ObjectNode b = JSON.createObjectNode();
		ObjectNode priv = b.putObject("extendedProperties").putObject("private");
		// Kept on the organizer's copy (and every occurrence of a series), so sync keeps the meeting's type.
		priv.put("utessaKind", e.getMeetingKind() == null ? "" : e.getMeetingKind());
		priv.put("utessaProject", e.getProjectId() == null ? "" : e.getProjectId().toString());
		if (create) {
			b.put("id", e.getProviderEventId());
			priv.put("utessaEventId", e.getId().toString());
			priv.put("utessaOrgId", e.getOrganizationId().toString());
			if (e.getRecurrence() != null) {
				b.putArray("recurrence").add(e.getRecurrence());
			}
		}
		b.put("summary", e.getTitle() == null ? "" : e.getTitle());
		b.put("description", e.getDescription() == null ? "" : e.getDescription());
		b.put("location", e.getLocation() == null ? "" : e.getLocation());
		if (e.isAllDay()) {
			b.putObject("start").put("date", e.getStartDate().toString());
			b.putObject("end").put("date", e.getEndDate().toString());
		} else {
			ZoneId zone = GoogleSyncService.zoneOf(e.getTimeZone());
			b.set("start", timeJson(e.getStartsAt(), zone));
			b.set("end", timeJson(e.getEndsAt(), zone));
		}
		List<CalEventAttendee> guests = attendees.findByEventIdOrderByOrganizerDescDisplayNameAsc(e.getId());
		ArrayNode list = b.putArray("attendees");
		for (CalEventAttendee a : guests) {
			ObjectNode g = list.addObject().put("email", a.getEmail());
			if (a.isOptional()) {
				g.put("optional", true);
			}
			if (a.isResource()) {
				g.put("resource", true);
			}
			if (a.getResponseStatus() != null) {
				g.put("responseStatus", a.getResponseStatus());
			}
		}
		b.set("reminders", remindersJson(e.getReminderMinutes()));
		if (e.isMeetWanted() && e.getMeetUrl() == null) {
			b.set("conferenceData", meetRequest(e.getProviderEventId() + "-m" + Math.max(1, e.getMeetVersion())));
		} else if (!e.isMeetWanted() && (e.getMeetUrl() != null || e.getConferenceId() != null)) {
			b.putNull("conferenceData");
		}
		return b;
	}

	private static ObjectNode meetRequest(String requestId) {
		ObjectNode conf = JSON.createObjectNode();
		ObjectNode create = conf.putObject("createRequest");
		create.put("requestId", requestId);
		create.putObject("conferenceSolutionKey").put("type", "hangoutsMeet");
		return conf;
	}

	/**
	 * Google needs full RFC 3339 times with seconds ("2026-12-14T13:00:00+05:00"). Java's OffsetDateTime.toString()
	 * leaves the seconds out when they are zero ("13:00+05:00"), which Google refuses with "Bad Request".
	 */
	static String rfc3339(Instant at, ZoneId zone) {
		return java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX").format(at.atZone(zone));
	}

	private static ObjectNode timeJson(Instant at, ZoneId zone) {
		ObjectNode t = JSON.createObjectNode();
		t.put("dateTime", rfc3339(at, zone));
		t.put("timeZone", zone.getId());
		return t;
	}

	private static ObjectNode remindersJson(Integer minutes) {
		ObjectNode r = JSON.createObjectNode();
		if (minutes == null) {
			r.put("useDefault", true);
		} else {
			r.put("useDefault", false);
			r.putArray("overrides").addObject().put("method", "popup").put("minutes", minutes);
		}
		return r;
	}

	private static ObjectNode shifted(JsonNode time, Duration shift) {
		ObjectNode t = JSON.createObjectNode();
		if (time.hasNonNull("date")) {
			long days = Math.round(shift.toHours() / 24.0);
			t.put("date", LocalDate.parse(time.path("date").asText()).plusDays(days).toString());
		} else {
			ZoneId zone = GoogleSyncService.zoneOf(time.path("timeZone").asText(null));
			Instant at = GoogleSyncService.parseInstant(time.path("dateTime").asText(null));
			t.put("dateTime", rfc3339((at == null ? Instant.now() : at).plus(shift), zone));
			if (time.hasNonNull("timeZone")) {
				t.put("timeZone", zone.getId());
			}
		}
		return t;
	}

	/** Keeps existing guests' answers and rooms; adds new guests; drops removed ones. */
	private static List<JsonNode> mergeGuests(JsonNode existing, List<AttendeeInput> wanted, String selfEmail) {
		Map<String, JsonNode> before = new HashMap<>();
		List<JsonNode> keep = new ArrayList<>();
		existing.forEach(a -> {
			String email = a.path("email").asText("").toLowerCase(Locale.ROOT);
			if (a.path("resource").asBoolean(false) || a.path("self").asBoolean(false) || email.equalsIgnoreCase(selfEmail)) {
				keep.add(a);
			} else {
				before.put(email, a);
			}
		});
		for (AttendeeInput g : wanted) {
			JsonNode old = before.get(g.email());
			ObjectNode n = old == null ? JSON.createObjectNode().put("email", g.email()) : ((ObjectNode) old.deepCopy());
			if (g.optional()) {
				n.put("optional", true);
			} else {
				n.remove("optional");
			}
			keep.add(n);
		}
		return keep;
	}

	private static ArrayNode guestsJson(List<JsonNode> guests) {
		ArrayNode a = JSON.createArrayNode();
		guests.forEach(a::add);
		return a;
	}

	private Outcome later(Plan plan, String error, long started) {
		log(plan, "RETRY", error, started);
		return tx.execute(s -> {
			CalEvent row = events.findById(plan.eventId()).orElse(null);
			if (row == null) {
				return new Outcome(Kind.DONE, null, plan.eventId());
			}
			int attempts = row.getWriteAttempts() + 1;
			row.setWriteAttempts(attempts);
			if (attempts > BACKOFF.length) {
				row.setWriteStatus(CalEvent.WRITE_FAILED);
				row.setNextWriteAt(null);
				row.setWriteError(cut("Not saved to Google: " + error, 500));
				events.save(row);
				return new Outcome(Kind.FAILED, row.getWriteError(), plan.eventId());
			}
			row.setNextWriteAt(Instant.now().plus(BACKOFF[attempts - 1]));
			row.setWriteError(cut("Waiting for Google: " + error, 500));
			events.save(row);
			return new Outcome(Kind.QUEUED, row.getWriteError(), plan.eventId());
		});
	}

	/** Loads Google's current version over the row (after a 412, or to undo a refused change). */
	private void reloadFromGoogle(Plan plan, boolean keepMessage) {
		try {
			JsonNode current = tokens.calendarGet(plan.connectionId(), eventPathFor(plan));
			sync.applyWriteResult(plan.calendarId(), current);
			if (keepMessage) {
				tx.executeWithoutResult(s -> events.findById(plan.eventId()).ifPresent(row -> {
					row.setWriteError("Your change was not saved because the meeting changed in Google Calendar.");
					events.save(row);
				}));
			}
		} catch (RuntimeException ex) {
			tx.executeWithoutResult(s -> events.findById(plan.eventId()).ifPresent(row -> {
				row.setWriteStatus(CalEvent.WRITE_FAILED);
				row.setWriteError("The meeting changed in Google Calendar and could not be reloaded. Sync again.");
				events.save(row);
			}));
		}
	}

	/** Checks again on Meet links Google was still making (called by the job). */
	void checkMeet(UUID eventId) {
		Plan plan = tx.execute(s -> {
			CalEvent e = events.findById(eventId).orElse(null);
			if (e == null || !CalEvent.MEET_PENDING.equals(e.getMeetStatus()) || e.hasLocalChange()) {
				return null;
			}
			if (e.getUpdatedAt() != null && e.getUpdatedAt().isBefore(Instant.now().minus(Duration.ofHours(1)))) {
				e.setMeetStatus(CalEvent.MEET_FAILED);
				events.save(e);
				return null;
			}
			return new Plan(eventId, e.getCalendarId(), e.getConnectionId(), CalEvent.ACTION_UPDATE, "GET", null, null, null, false);
		});
		if (plan == null) {
			return;
		}
		try {
			sync.applyWriteResult(plan.calendarId(), tokens.calendarGet(plan.connectionId(), eventPathFor(plan)));
		} catch (RuntimeException ex) {
			log.debug("Meet link check failed for event {}: {}", eventId, ex.toString());
		}
	}

	/* ── Helpers ────────────────────────────────────────────────────────── */

	private CalConnection connected(UserPrincipal p) {
		CalConnection c = connections.findByOrganizationIdAndUserIdAndProvider(p.organizationId(), p.userId(), CalConnection.PROVIDER_GOOGLE)
				.orElseThrow(() -> ApiException.conflict("Connect your Google account first."));
		if (!c.isConnected()) {
			throw ApiException.conflict(GoogleTokens.RECONNECT_MESSAGE);
		}
		return c;
	}

	private CalCalendar writableCalendar(CalConnection c, UUID calendarId) {
		CalCalendar cal = calendarId == null
				? calendars.findByConnectionIdOrderByPrimaryDescNameAsc(c.getId()).stream().filter(CalCalendar::isPrimary).findFirst().orElse(null)
				: calendars.findByIdAndOrganizationIdAndConnectionId(calendarId, c.getOrganizationId(), c.getId()).orElse(null);
		if (cal == null) {
			throw ApiException.badRequest("Choose one of your Google calendars.");
		}
		if (!"owner".equals(cal.getAccessRole()) && !"writer".equals(cal.getAccessRole())) {
			throw ApiException.badRequest("You can't add meetings to “" + cal.getName() + "”. Choose a calendar you can edit.");
		}
		if (!cal.isShown()) {
			throw ApiException.badRequest("Show “" + cal.getName() + "” on your calendar first.");
		}
		return cal;
	}

	/** The person's own event, which Google lets them change. */
	private CalEvent editable(UserPrincipal p, CalConnection c, UUID eventId) {
		CalEvent e = events.findByIdAndOrganizationIdAndConnectionId(eventId, p.organizationId(), c.getId())
				.orElseThrow(() -> ApiException.notFound("Event not found."));
		CalCalendar cal = calendars.findById(e.getCalendarId()).filter(CalCalendar::isShown)
				.orElseThrow(() -> ApiException.notFound("Event not found."));
		if (CalEvent.ACTION_DELETE.equals(e.getWriteAction())) {
			throw ApiException.notFound("Event not found.");
		}
		if (!CalendarEventService.canEdit(e, cal)) {
			throw ApiException.forbidden("Only the organizer can change this meeting. Open it in Google to reply or suggest a new time.");
		}
		return e;
	}

	private Wanted validate(MeetingRequest r, CalConnection c, boolean creating) {
		if (r == null) {
			throw ApiException.badRequest("Fill in the meeting.");
		}
		String title = blankToNull(r.title());
		if (title == null) {
			throw ApiException.badRequest("Give the meeting a title.");
		}
		if (title.length() > 500) {
			throw ApiException.badRequest("Keep the title under 500 characters.");
		}
		String description = r.description() == null ? null : r.description().strip();
		if (description != null && description.length() > 8000) {
			throw ApiException.badRequest("Keep the details under 8,000 characters.");
		}
		String location = blankToNull(r.location());
		if (location != null && location.length() > 1000) {
			throw ApiException.badRequest("Keep the location under 1,000 characters.");
		}
		ZoneId zone;
		try {
			zone = r.timeZone() == null || r.timeZone().isBlank() ? GoogleSyncService.zoneOf(c.getTimeZone()) : ZoneId.of(r.timeZone());
		} catch (Exception ex) {
			throw ApiException.badRequest("Choose a valid time zone.");
		}
		Instant startsAt;
		Instant endsAt;
		LocalDate startDate = null;
		LocalDate endExclusive = null;
		if (r.allDay()) {
			if (r.startDate() == null) {
				throw ApiException.badRequest("Choose the day.");
			}
			startDate = r.startDate();
			LocalDate last = r.endDate() == null ? startDate : r.endDate();
			if (last.isBefore(startDate)) {
				throw ApiException.badRequest("The last day must be on or after the first day.");
			}
			endExclusive = last.plusDays(1);
			startsAt = startDate.atStartOfDay(zone).toInstant();
			endsAt = endExclusive.atStartOfDay(zone).toInstant();
		} else {
			LocalDateTime start = r.start();
			LocalDateTime end = r.end();
			if (start == null || end == null) {
				throw ApiException.badRequest("Choose when the meeting starts and ends.");
			}
			startsAt = start.atZone(zone).toInstant();
			endsAt = end.atZone(zone).toInstant();
			if (!endsAt.isAfter(startsAt)) {
				throw ApiException.badRequest("The end must be after the start.");
			}
			if (Duration.between(startsAt, endsAt).compareTo(Duration.ofDays(14)) > 0) {
				throw ApiException.badRequest("A meeting can last at most 14 days.");
			}
		}
		List<AttendeeInput> guests = guests(r.attendees(), c.getAccountEmail());
		Integer reminder = r.reminderMinutes();
		if (reminder != null && (reminder < 0 || reminder > 40320)) {
			throw ApiException.badRequest("A reminder can be at most 4 weeks before.");
		}
		String rrule = creating ? rrule(r.repeat(), r.allDay(), startsAt, zone) : null;
		return new Wanted(title, description, location, r.allDay(), startsAt, endsAt, startDate, endExclusive, zone.getId(),
				guests, r.meet(), r.notifyGuests() == null || r.notifyGuests(), rrule, reminder);
	}

	private static List<AttendeeInput> guests(List<AttendeeInput> input, String selfEmail) {
		Map<String, AttendeeInput> out = new LinkedHashMap<>();
		if (input != null) {
			for (AttendeeInput a : input) {
				if (a == null || a.email() == null || a.email().isBlank()) {
					continue;
				}
				String email = a.email().strip().toLowerCase(Locale.ROOT);
				if (email.length() > 320 || !EMAIL.matcher(email).matches()) {
					throw ApiException.badRequest("“" + a.email().strip() + "” is not a valid email address.");
				}
				if (!email.equalsIgnoreCase(selfEmail)) {
					out.putIfAbsent(email, new AttendeeInput(email, a.optional()));
				}
			}
		}
		if (out.size() > MAX_GUESTS) {
			throw ApiException.badRequest("Invite at most " + MAX_GUESTS + " guests.");
		}
		return new ArrayList<>(out.values());
	}

	/** RRULE from the simple repeat choice (never from raw client text). */
	static String rrule(RepeatInput repeat, boolean allDay, Instant start, ZoneId zone) {
		if (repeat == null || repeat.frequency() == null || repeat.frequency().isBlank() || "NONE".equals(repeat.frequency())) {
			return null;
		}
		StringBuilder rule = new StringBuilder("RRULE:");
		DayOfWeek day = start.atZone(zone).getDayOfWeek();
		switch (repeat.frequency()) {
			case "DAILY" -> rule.append("FREQ=DAILY");
			case "WEEKDAYS" -> rule.append("FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR");
			case "WEEKLY" -> rule.append("FREQ=WEEKLY;BYDAY=").append(day.name().substring(0, 2));
			case "MONTHLY" -> rule.append("FREQ=MONTHLY");
			default -> throw ApiException.badRequest("Choose how the meeting repeats.");
		}
		int interval = repeat.interval() == null ? 1 : repeat.interval();
		if (interval < 1 || interval > 30) {
			throw ApiException.badRequest("Repeat every 1 to 30 periods.");
		}
		if (interval > 1) {
			rule.append(";INTERVAL=").append(interval);
		}
		if (repeat.until() != null && repeat.count() != null) {
			throw ApiException.badRequest("End the repeat on a date or after a number of times, not both.");
		}
		if (repeat.until() != null) {
			if (repeat.until().isBefore(start.atZone(zone).toLocalDate())) {
				throw ApiException.badRequest("The repeat must end after the first meeting.");
			}
			rule.append(";UNTIL=").append(allDay ? repeat.until().format(UNTIL_DATE)
					: repeat.until().atTime(23, 59, 59).atZone(zone).withZoneSameInstant(ZoneOffset.UTC).format(UNTIL_UTC));
		} else if (repeat.count() != null) {
			if (repeat.count() < 2 || repeat.count() > 500) {
				throw ApiException.badRequest("Repeat 2 to 500 times.");
			}
			rule.append(";COUNT=").append(repeat.count());
		}
		return rule.toString();
	}

	/** A meeting linked to records the person can't open can only be changed by someone who can. */
	private void requireCanSeeLinks(UserPrincipal p, CalEvent e) {
		if (e.hasCrmLink() && !linkService.canSee(p, e)) {
			throw ApiException.forbidden("This meeting is linked to a record you can't open, so you can't change it here.");
		}
	}

	/** What Google gets: for a patient meeting with neutral titles on, a neutral title and no details. */
	private static Wanted forGoogle(Wanted w, MeetingLinkService.Resolved links) {
		if (!links.any() || !links.neutral()) {
			return w;
		}
		return new Wanted(MeetingLinkService.neutralTitle(w.meet()), null, w.location(), w.allDay(), w.startsAt(), w.endsAt(),
				w.startDate(), w.endDateExclusive(), w.timeZone(), w.guests(), w.meet(), w.notifyGuests(), w.rrule(), w.reminder());
	}

	/** CRM links and the real title/details (kept only in Utessa when Google sees neutral ones). */
	private static void setLinks(CalEvent e, MeetingLinkService.Resolved links, Wanted w, String invite) {
		e.setPatientId(links.patientId());
		e.setOpportunityId(links.opportunityId());
		e.setReferralId(links.referralId());
		e.setAppointmentId(links.appointmentId());
		boolean neutral = links.any() && links.neutral();
		e.setPrivateTitle(neutral ? w.title() : null);
		e.setPrivateDescription(neutral ? blankToNull(w.description()) : null);
		e.setPatientInvite(invite);
	}

	private static void apply(CalEvent e, Wanted w) {
		e.setTitle(w.title());
		e.setDescription(w.description());
		e.setLocation(w.location());
		e.setAllDay(w.allDay());
		e.setStartsAt(w.startsAt());
		e.setEndsAt(w.endsAt());
		e.setStartDate(w.startDate());
		e.setEndDate(w.endDateExclusive());
		e.setTimeZone(w.timeZone());
		e.setNotifyAttendees(w.notifyGuests());
		e.setReminderMinutes(w.reminder());
	}

	private static void markPending(CalEvent e, String action, String scope) {
		e.setWriteStatus(CalEvent.WRITE_PENDING);
		e.setWriteAction(action);
		e.setWriteScope(scope);
		e.setWriteAttempts(0);
		e.setNextWriteAt(Instant.now());
		e.setWriteError(null);
	}

	private static void clearWrite(CalEvent e) {
		e.setWriteStatus(CalEvent.WRITE_NONE);
		e.setWriteAction(null);
		e.setWriteScope(null);
		e.setWriteAttempts(0);
		e.setNextWriteAt(null);
		e.setWriteError(null);
	}

	/** Replaces the guest rows, keeping answers of guests who stay, the organizer's own row and rooms. */
	private void replaceGuests(CalEvent e, List<AttendeeInput> wanted, String selfEmail) {
		List<CalEventAttendee> current = attendees.findByEventIdOrderByOrganizerDescDisplayNameAsc(e.getId());
		Map<String, CalEventAttendee> byEmail = new HashMap<>();
		Set<String> wantedEmails = new HashSet<>();
		wanted.forEach(g -> wantedEmails.add(g.email()));
		List<CalEventAttendee> drop = new ArrayList<>();
		boolean hasSelf = false;
		for (CalEventAttendee a : current) {
			String email = a.getEmail() == null ? "" : a.getEmail().toLowerCase(Locale.ROOT);
			if (a.isSelf() || a.isResource() || email.equalsIgnoreCase(selfEmail)) {
				hasSelf |= a.isSelf() || email.equalsIgnoreCase(selfEmail);
				continue;
			}
			if (wantedEmails.contains(email)) {
				byEmail.put(email, a);
			} else {
				drop.add(a);
			}
		}
		attendees.deleteAll(drop);
		List<CalEventAttendee> save = new ArrayList<>();
		if (!hasSelf && !wanted.isEmpty() && selfEmail != null) {
			CalEventAttendee self = new CalEventAttendee();
			self.setOrganizationId(e.getOrganizationId());
			self.setEventId(e.getId());
			self.setEmail(selfEmail.toLowerCase(Locale.ROOT));
			self.setSelf(true);
			self.setOrganizer(e.isOrganizerSelf());
			self.setResponseStatus("accepted");
			save.add(self);
		}
		for (AttendeeInput g : wanted) {
			CalEventAttendee a = byEmail.get(g.email());
			if (a == null) {
				a = new CalEventAttendee();
				a.setOrganizationId(e.getOrganizationId());
				a.setEventId(e.getId());
				a.setEmail(g.email());
				a.setResponseStatus("needsAction");
			}
			a.setOptional(g.optional());
			save.add(a);
		}
		attendees.saveAll(save);
	}

	private void deleteLocal(UUID eventId) {
		events.findById(eventId).ifPresent(e -> {
			attendees.deleteByEventId(e.getId());
			events.delete(e);
		});
	}

	private void deleteAfterCancel(UUID eventId) {
		events.findById(eventId).ifPresent(e -> {
			if (CalEvent.SCOPE_ALL.equals(e.getWriteScope()) && e.getRecurringEventId() != null) {
				events.findByCalendarIdAndRecurringEventId(e.getCalendarId(), e.getRecurringEventId()).forEach(x -> {
					attendees.deleteByEventId(x.getId());
					events.delete(x);
				});
			} else {
				attendees.deleteByEventId(e.getId());
				events.delete(e);
			}
		});
	}

	private EventDetail detailAfter(UserPrincipal p, UUID eventId) {
		if (events.findById(eventId).isPresent()) {
			return eventsView.detail(p, eventId);
		}
		return null; // a repeating meeting: Google's copies arrive with the sync
	}

	/** Meetings with guests outside the practice are recorded (counts only, never titles). */
	private void auditGuests(UserPrincipal p, String action, List<AttendeeInput> guests, boolean notify) {
		if (guests.isEmpty()) {
			return;
		}
		Set<String> members = new HashSet<>();
		for (Membership m : memberships.findByOrganizationId(p.organizationId())) {
			users.findById(m.getUserId()).map(User::getEmail).map(e -> e.toLowerCase(Locale.ROOT)).ifPresent(members::add);
			connections.findByOrganizationIdAndUserIdAndProvider(p.organizationId(), m.getUserId(), CalConnection.PROVIDER_GOOGLE)
					.map(CalConnection::getAccountEmail).filter(Objects::nonNull).map(e -> e.toLowerCase(Locale.ROOT)).ifPresent(members::add);
		}
		long outside = guests.stream().filter(g -> !members.contains(g.email().toLowerCase(Locale.ROOT))).count();
		if (outside == 0) {
			return;
		}
		audit.record(p.organizationId(), p.userId(), p.userId(), action,
				guests.size() + " guest" + (guests.size() == 1 ? "" : "s") + ", " + outside + " outside the practice; invites "
						+ (notify ? "sent" : "not sent"));
	}

	private void log(Plan plan, String result, String error, long started) {
		tx.executeWithoutResult(s -> {
			CalSyncLog l = new CalSyncLog();
			CalConnection c = connections.findById(plan.connectionId()).orElse(null);
			if (c == null) {
				return;
			}
			l.setOrganizationId(c.getOrganizationId());
			l.setConnectionId(plan.connectionId());
			l.setCalendarId(plan.calendarId());
			l.setDirection("OUT");
			l.setAction(plan.action());
			l.setResult(result);
			l.setChanged("OK".equals(result) && !CalEvent.ACTION_DELETE.equals(plan.action()) ? 1 : 0);
			l.setRemoved("OK".equals(result) && CalEvent.ACTION_DELETE.equals(plan.action()) ? 1 : 0);
			l.setError(cut(error, 500));
			l.setDurationMs((int) Math.min(Integer.MAX_VALUE, System.currentTimeMillis() - started));
			syncLog.save(l);
		});
	}

	private void writeLog(CalEvent instance, String action, String result, String error, long started) {
		tx.executeWithoutResult(s -> {
			CalSyncLog l = new CalSyncLog();
			l.setOrganizationId(instance.getOrganizationId());
			l.setConnectionId(instance.getConnectionId());
			l.setCalendarId(instance.getCalendarId());
			l.setDirection("OUT");
			l.setAction(action);
			l.setResult(result);
			l.setChanged("OK".equals(result) ? 1 : 0);
			l.setError(cut(error, 500));
			l.setDurationMs((int) Math.min(Integer.MAX_VALUE, System.currentTimeMillis() - started));
			syncLog.save(l);
		});
	}

	private static String eventPath(CalCalendar cal, String providerEventId) {
		return "/calendars/" + GoogleSyncService.pathSegment(cal.getProviderCalendarId()) + "/events/" + GoogleClient.enc(providerEventId);
	}

	/** Network trouble, Google errors and rate limits: worth trying again later. */
	static boolean transientError(GoogleApiException ex) {
		return ex.status() == 0 || ex.status() >= 500 || ex.status() == 429
				|| (ex.status() == 403 && ("rateLimitExceeded".equals(ex.reason()) || "userRateLimitExceeded".equals(ex.reason())));
	}

	private static String plain(GoogleApiException ex) {
		return ex.getMessage() == null ? "Google returned an error." : ex.getMessage();
	}

	private static String blankToNull(String v) {
		return v == null || v.isBlank() ? null : v.strip();
	}

	private static String cut(String v, int max) {
		return v == null || v.length() <= max ? v : v.substring(0, max);
	}
}
