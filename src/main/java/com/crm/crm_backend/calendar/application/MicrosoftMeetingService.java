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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.calendar.api.CalendarDtos.AttendeeInput;
import com.crm.crm_backend.calendar.api.CalendarDtos.EventDetail;
import com.crm.crm_backend.calendar.api.CalendarDtos.MeetingLinks;
import com.crm.crm_backend.calendar.api.CalendarDtos.MeetingRequest;
import com.crm.crm_backend.calendar.api.CalendarDtos.RepeatInput;
import com.crm.crm_backend.calendar.application.MicrosoftClient.MicrosoftApiException;
import com.crm.crm_backend.calendar.domain.CalCalendar;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.domain.CalEvent;
import com.crm.crm_backend.calendar.infrastructure.CalCalendarRepository;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.calendar.infrastructure.CalEventAttendeeRepository;
import com.crm.crm_backend.calendar.infrastructure.CalEventRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Meetings made and changed from Utessa in a Microsoft 365 / Outlook calendar, with a Microsoft Teams link (phase 8).
 * Changes are sent to Microsoft at once; if Microsoft can't be reached the person sees the error and nothing is kept.
 * Team meeting types work as with Google. Patient meetings and AI notes stay Google-only (they need Google's BAA and
 * Meet transcripts).
 */
@Service
public class MicrosoftMeetingService {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
	private static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
	private static final int MAX_GUESTS = 100;
	/** Utessa's own named properties on Outlook events (kept on every occurrence of a series). */
	static final String PROP_SET = "{6d3a5b8e-2c1f-4f7a-9b0e-5a1c3e7d9f21}";
	static final String PROP_KIND = "String " + PROP_SET + " Name utessaKind";
	static final String PROP_PROJECT = "String " + PROP_SET + " Name utessaProject";

	private final MicrosoftCalendarService calendarService;
	private final MicrosoftTokens tokens;
	private final CalConnectionRepository connections;
	private final CalCalendarRepository calendars;
	private final CalEventRepository events;
	private final CalEventAttendeeRepository attendees;
	private final CalendarEventService eventsView;
	private final TeamMeetingService teamMeetings;
	private final CalendarAudit audit;
	private final TransactionTemplate tx;

	public MicrosoftMeetingService(MicrosoftCalendarService calendarService, MicrosoftTokens tokens,
			CalConnectionRepository connections, CalCalendarRepository calendars, CalEventRepository events,
			CalEventAttendeeRepository attendees, CalendarEventService eventsView, TeamMeetingService teamMeetings,
			CalendarAudit audit, PlatformTransactionManager txManager) {
		this.calendarService = calendarService;
		this.tokens = tokens;
		this.connections = connections;
		this.calendars = calendars;
		this.events = events;
		this.attendees = attendees;
		this.eventsView = eventsView;
		this.teamMeetings = teamMeetings;
		this.audit = audit;
		this.tx = new TransactionTemplate(txManager);
	}

	/* ── Which provider handles a request ─────────────────────────────── */

	/** True when the calendar is one of the person's Outlook calendars. */
	public boolean ownsCalendar(UserPrincipal p, UUID calendarId) {
		if (calendarId == null) {
			return false;
		}
		return calendars.findById(calendarId)
				.flatMap(cal -> connections.findById(cal.getConnectionId()))
				.filter(c -> c.getUserId().equals(p.userId()) && c.getOrganizationId().equals(p.organizationId()))
				.map(c -> CalConnection.PROVIDER_MICROSOFT.equals(c.getProvider())).orElse(false);
	}

	/** True when the event is in one of the person's Outlook calendars. */
	public boolean ownsEvent(UserPrincipal p, UUID eventId) {
		return events.findById(eventId)
				.flatMap(e -> connections.findById(e.getConnectionId()))
				.filter(c -> c.getUserId().equals(p.userId()) && c.getOrganizationId().equals(p.organizationId()))
				.map(c -> CalConnection.PROVIDER_MICROSOFT.equals(c.getProvider())).orElse(false);
	}

	/* ── Create / change / cancel ─────────────────────────────────────── */

	private record Wanted(String title, String description, String location, boolean allDay, Instant startsAt,
			Instant endsAt, LocalDate startDate, LocalDate endExclusive, List<AttendeeInput> guests, boolean teams,
			Integer reminder, ObjectNode recurrence) {
	}

	public EventDetail create(UserPrincipal p, MeetingRequest r) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = calendarService.requireConnected(p);
		CalCalendar cal = writable(c, r.calendarId());
		refuseGoogleOnly(r);
		Wanted w = validate(r, c, true);
		TeamMeetingService.Kind kind = teamMeetings.check(p, r.kind(), r.projectId(), w.guests(), false, w.recurrence() != null, null);
		ObjectNode body = eventJson(w, kind, true);
		body.put("transactionId", UUID.randomUUID().toString());
		JsonNode created;
		try {
			created = tokens.send(c.getId(), "POST", "/me/calendars/" + GoogleClient.enc(cal.getProviderCalendarId()) + "/events", body);
		} catch (MicrosoftApiException ex) {
			throw ApiException.badRequest("Outlook did not save the meeting: " + ex.getMessage());
		}
		UUID id = tx.execute(s -> {
			CalEvent e = calendarService.upsert(c, cal, created, true);
			e.setOrigin(CalEvent.ORIGIN_UTESSA);
			e.setCreatedByUserId(p.userId());
			e.setMeetingKind(kind.kind());
			e.setProjectId(kind.projectId());
			events.save(e);
			return e.getId();
		});
		if (w.recurrence() != null) {
			// Outlook returns the series; its occurrences come in with the next sync.
			calendarService.syncCalendar(cal.getId());
		}
		auditGuests(p, CalendarAudit.MEETING_CREATED, w.guests());
		return events.findById(id).isPresent() ? eventsView.detail(p, id) : null;
	}

	/** scope ALL changes the whole series (title, details, guests, Teams, reminder; not the times). */
	public EventDetail update(UserPrincipal p, UUID eventId, String scope, MeetingRequest r) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = calendarService.requireConnected(p);
		CalEvent e = editable(p, c, eventId);
		CalCalendar cal = calendars.findById(e.getCalendarId()).orElseThrow();
		refuseGoogleOnly(r);
		Wanted w = validate(r, c, false);
		boolean series = CalEvent.SCOPE_ALL.equals(scope) && e.getRecurringEventId() != null;
		TeamMeetingService.Kind kind = teamMeetings.check(p, r.kind(), r.projectId(), w.guests(), false, e.getRecurringEventId() != null, e);
		ObjectNode body = eventJson(w, kind, !series);
		String target = series ? e.getRecurringEventId() : e.getProviderEventId();
		JsonNode saved;
		try {
			saved = tokens.send(c.getId(), "PATCH", "/me/events/" + GoogleClient.enc(target), body);
		} catch (MicrosoftApiException ex) {
			if (ex.status() == 404) {
				calendarService.syncCalendar(cal.getId());
				throw ApiException.conflict("This meeting is no longer in Outlook. The calendar was refreshed.");
			}
			throw ApiException.badRequest("Outlook did not save the change: " + ex.getMessage());
		}
		if (series) {
			calendarService.syncCalendar(cal.getId());
		} else {
			tx.executeWithoutResult(s -> {
				CalEvent row = calendarService.upsert(c, cal, saved, true);
				row.setMeetingKind(kind.kind());
				row.setProjectId(kind.projectId());
				events.save(row);
			});
		}
		auditGuests(p, CalendarAudit.MEETING_UPDATED, w.guests());
		return events.findById(eventId).isPresent() ? eventsView.detail(p, eventId) : null;
	}

	/** Cancels the meeting in Outlook (guests get Outlook's cancellation when notify is on). */
	public void delete(UserPrincipal p, UUID eventId, String scope, boolean notify) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = calendarService.requireConnected(p);
		CalEvent e = editable(p, c, eventId);
		boolean series = CalEvent.SCOPE_ALL.equals(scope) && e.getRecurringEventId() != null;
		String target = series ? e.getRecurringEventId() : e.getProviderEventId();
		boolean hasGuests = attendees.findByEventIdOrderByOrganizerDescDisplayNameAsc(e.getId()).stream()
				.anyMatch(a -> !a.isSelf() && !a.isOrganizer() && !a.isResource());
		try {
			if (notify && hasGuests && e.isOrganizerSelf()) {
				ObjectNode body = JSON.createObjectNode().put("comment", "");
				tokens.send(c.getId(), "POST", "/me/events/" + GoogleClient.enc(target) + "/cancel", body);
			} else {
				tokens.send(c.getId(), "DELETE", "/me/events/" + GoogleClient.enc(target), null);
			}
		} catch (MicrosoftApiException ex) {
			if (ex.status() != 404) {
				throw ApiException.badRequest("Outlook did not cancel the meeting: " + ex.getMessage());
			}
		}
		tx.executeWithoutResult(s -> {
			List<CalEvent> gone = new ArrayList<>();
			if (series) {
				gone.addAll(events.findByCalendarIdAndRecurringEventId(e.getCalendarId(), e.getRecurringEventId()));
			}
			events.findById(eventId).ifPresent(gone::add);
			gone.forEach(x -> attendees.deleteByEventId(x.getId()));
			events.deleteAll(gone);
		});
		audit.record(p.organizationId(), p.userId(), p.userId(), CalendarAudit.MEETING_CANCELLED,
				"Cancelled an Outlook meeting" + (series ? " series" : "") + (notify && hasGuests ? "; guests told" : ""));
	}

	/* ── Checks ──────────────────────────────────────────────────────── */

	private static void refuseGoogleOnly(MeetingRequest r) {
		MeetingLinks l = r.links();
		if (l != null && (l.patientId() != null || l.opportunityId() != null || l.referralId() != null || l.appointmentId() != null)) {
			throw ApiException.badRequest("Patient meetings can be booked in a Google calendar only (they need the Google BAA). Choose a Google calendar.");
		}
		if (Boolean.TRUE.equals(r.aiNotes())) {
			throw ApiException.badRequest("AI meeting notes work with Google Meet only. Choose a Google calendar.");
		}
	}

	private CalCalendar writable(CalConnection c, UUID calendarId) {
		CalCalendar cal = calendarId == null
				? calendars.findByConnectionIdAndShownTrue(c.getId()).stream().filter(CalCalendar::isPrimary).findFirst().orElse(null)
				: calendars.findByIdAndOrganizationIdAndConnectionId(calendarId, c.getOrganizationId(), c.getId()).orElse(null);
		if (cal == null) {
			throw ApiException.notFound("Calendar not found.");
		}
		if (!"owner".equals(cal.getAccessRole()) && !"writer".equals(cal.getAccessRole())) {
			throw ApiException.forbidden("You can only view this calendar. Choose one you can edit.");
		}
		return cal;
	}

	private CalEvent editable(UserPrincipal p, CalConnection c, UUID eventId) {
		CalEvent e = events.findByIdAndOrganizationIdAndConnectionId(eventId, p.organizationId(), c.getId())
				.orElseThrow(() -> ApiException.notFound("Event not found."));
		CalCalendar cal = calendars.findById(e.getCalendarId()).filter(CalCalendar::isShown)
				.orElseThrow(() -> ApiException.notFound("Event not found."));
		if (!CalendarEventService.canEdit(e, cal)) {
			throw ApiException.forbidden("Only the organizer can change this meeting. Open it in Outlook to reply.");
		}
		return e;
	}

	private Wanted validate(MeetingRequest r, CalConnection c, boolean creating) {
		if (r == null) {
			throw ApiException.badRequest("Fill in the meeting.");
		}
		String title = r.title() == null ? "" : r.title().strip();
		if (title.isEmpty()) {
			throw ApiException.badRequest("Give the meeting a title.");
		}
		if (title.length() > 255) {
			throw ApiException.badRequest("Keep the title under 255 characters.");
		}
		String description = r.description() == null ? null : r.description().strip();
		if (description != null && description.length() > 8000) {
			throw ApiException.badRequest("Keep the details under 8,000 characters.");
		}
		String location = r.location() == null || r.location().isBlank() ? null : r.location().strip();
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
			startsAt = startDate.atStartOfDay(ZoneOffset.UTC).toInstant();
			endsAt = endExclusive.atStartOfDay(ZoneOffset.UTC).toInstant();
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
		Map<String, AttendeeInput> guests = new LinkedHashMap<>();
		if (r.attendees() != null) {
			for (AttendeeInput a : r.attendees()) {
				if (a == null || a.email() == null || a.email().isBlank()) {
					continue;
				}
				String email = a.email().strip().toLowerCase(Locale.ROOT);
				if (email.length() > 320 || !EMAIL.matcher(email).matches()) {
					throw ApiException.badRequest("“" + a.email().strip() + "” is not a valid email address.");
				}
				if (!email.equalsIgnoreCase(c.getAccountEmail())) {
					guests.putIfAbsent(email, new AttendeeInput(email, a.optional()));
				}
			}
		}
		if (guests.size() > MAX_GUESTS) {
			throw ApiException.badRequest("Invite at most " + MAX_GUESTS + " guests.");
		}
		Integer reminder = r.reminderMinutes();
		if (reminder != null && (reminder < 0 || reminder > 40320)) {
			throw ApiException.badRequest("A reminder can be at most 4 weeks before.");
		}
		ObjectNode recurrence = creating ? recurrence(r.repeat(), r.allDay() ? startDate : start(startsAt, zone), zone) : null;
		return new Wanted(title, description, location, r.allDay(), startsAt, endsAt, startDate, endExclusive,
				new ArrayList<>(guests.values()), r.meet(), reminder, recurrence);
	}

	private static LocalDate start(Instant at, ZoneId zone) {
		return at.atZone(zone).toLocalDate();
	}

	/** Graph's repeat pattern from the simple repeat choice (never from raw client text). */
	static ObjectNode recurrence(RepeatInput repeat, LocalDate first, ZoneId zone) {
		if (repeat == null || repeat.frequency() == null || repeat.frequency().isBlank() || "NONE".equals(repeat.frequency())) {
			return null;
		}
		ObjectNode rec = JSON.createObjectNode();
		ObjectNode pattern = rec.putObject("pattern");
		int interval = repeat.interval() == null ? 1 : repeat.interval();
		if (interval < 1 || interval > 30) {
			throw ApiException.badRequest("Repeat every 1 to 30 periods.");
		}
		pattern.put("interval", interval);
		DayOfWeek day = first.getDayOfWeek();
		switch (repeat.frequency()) {
			case "DAILY" -> pattern.put("type", "daily");
			case "WEEKDAYS" -> {
				pattern.put("type", "weekly");
				ArrayNode days = pattern.putArray("daysOfWeek");
				List.of("monday", "tuesday", "wednesday", "thursday", "friday").forEach(days::add);
			}
			case "WEEKLY" -> {
				pattern.put("type", "weekly");
				pattern.putArray("daysOfWeek").add(day.name().toLowerCase(Locale.ROOT));
			}
			case "MONTHLY" -> {
				pattern.put("type", "absoluteMonthly");
				pattern.put("dayOfMonth", first.getDayOfMonth());
			}
			default -> throw ApiException.badRequest("Choose how the meeting repeats.");
		}
		ObjectNode range = rec.putObject("range");
		range.put("startDate", first.toString());
		range.put("recurrenceTimeZone", zone.getId());
		if (repeat.until() != null && repeat.count() != null) {
			throw ApiException.badRequest("End the repeat on a date or after a number of times, not both.");
		}
		if (repeat.until() != null) {
			if (repeat.until().isBefore(first)) {
				throw ApiException.badRequest("The repeat must end after the first meeting.");
			}
			range.put("type", "endDate");
			range.put("endDate", repeat.until().toString());
		} else if (repeat.count() != null) {
			if (repeat.count() < 2 || repeat.count() > 500) {
				throw ApiException.badRequest("Repeat 2 to 500 times.");
			}
			range.put("type", "numbered");
			range.put("numberOfOccurrences", repeat.count());
		} else {
			range.put("type", "noEnd");
		}
		return rec;
	}

	/** The Outlook event. {@code withTimes} = false for a whole-series change (Outlook keeps the series' times). */
	private static ObjectNode eventJson(Wanted w, TeamMeetingService.Kind kind, boolean withTimes) {
		ObjectNode b = JSON.createObjectNode();
		b.put("subject", w.title());
		b.putObject("body").put("contentType", "text").put("content", w.description() == null ? "" : w.description());
		b.putObject("location").put("displayName", w.location() == null ? "" : w.location());
		if (withTimes) {
			b.put("isAllDay", w.allDay());
			b.set("start", time(w.allDay() ? w.startDate().atStartOfDay() : LocalDateTime.ofInstant(w.startsAt(), ZoneOffset.UTC)));
			b.set("end", time(w.allDay() ? w.endExclusive().atStartOfDay() : LocalDateTime.ofInstant(w.endsAt(), ZoneOffset.UTC)));
		}
		ArrayNode list = b.putArray("attendees");
		for (AttendeeInput g : w.guests()) {
			ObjectNode a = list.addObject();
			a.putObject("emailAddress").put("address", g.email());
			a.put("type", g.optional() ? "optional" : "required");
		}
		b.put("isOnlineMeeting", w.teams());
		if (w.teams()) {
			b.put("onlineMeetingProvider", "teamsForBusiness");
		}
		if (w.reminder() != null) {
			b.put("isReminderOn", true);
			b.put("reminderMinutesBeforeStart", w.reminder());
		}
		if (w.recurrence() != null) {
			b.set("recurrence", w.recurrence());
		}
		ArrayNode props = b.putArray("singleValueExtendedProperties");
		props.addObject().put("id", PROP_KIND).put("value", kind.kind() == null ? "" : kind.kind());
		props.addObject().put("id", PROP_PROJECT).put("value", kind.projectId() == null ? "" : kind.projectId().toString());
		return b;
	}

	private static ObjectNode time(LocalDateTime utc) {
		return JSON.createObjectNode().put("dateTime", LOCAL.format(utc)).put("timeZone", "UTC");
	}

	private void auditGuests(UserPrincipal p, String action, List<AttendeeInput> guests) {
		Map<String, UUID> members = teamMeetings.memberEmails(p.organizationId());
		long outside = guests.stream().filter(g -> !members.containsKey(g.email())).count();
		if (outside > 0) {
			audit.record(p.organizationId(), p.userId(), p.userId(), action,
					"Outlook meeting with " + outside + (outside == 1 ? " guest" : " guests") + " outside the practice");
		}
	}
}
