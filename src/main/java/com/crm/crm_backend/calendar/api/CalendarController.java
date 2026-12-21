package com.crm.crm_backend.calendar.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

import com.crm.crm_backend.calendar.api.CalendarDtos.AuthorizeResponse;
import com.crm.crm_backend.calendar.api.CalendarDtos.CalendarAlert;
import com.crm.crm_backend.calendar.api.CalendarDtos.AppointmentMeetingRequest;
import com.crm.crm_backend.calendar.api.CalendarDtos.LinkedMeeting;
import com.crm.crm_backend.calendar.api.CalendarDtos.MeetingFollowUpRequest;
import com.crm.crm_backend.calendar.api.CalendarDtos.MeetingNotesRequest;
import com.crm.crm_backend.calendar.application.CrmMeetingService;
import com.crm.crm_backend.calendar.application.TeamMeetingService;
import com.crm.crm_backend.calendar.application.MeetingNotesService;
import com.crm.crm_backend.calendar.application.MicrosoftMeetingService;
import com.crm.crm_backend.calendar.api.CalendarDtos.AiNotesApproved;
import com.crm.crm_backend.calendar.api.CalendarDtos.AiNotesRequest;
import com.crm.crm_backend.calendar.api.CalendarDtos.AiNotesView;
import com.crm.crm_backend.calendar.api.CalendarDtos.TeamMeeting;
import com.crm.crm_backend.calendar.api.CalendarDtos.SyncLogEntry;
import com.crm.crm_backend.calendar.application.CalendarHealthService;
import com.crm.crm_backend.calendar.application.GooglePushService;
import com.crm.crm_backend.calendar.api.CalendarDtos.CalendarResponse;
import com.crm.crm_backend.calendar.api.CalendarDtos.EventDetail;
import com.crm.crm_backend.calendar.api.CalendarDtos.EventSummary;
import com.crm.crm_backend.calendar.api.CalendarDtos.FreeBusyRequest;
import com.crm.crm_backend.calendar.api.CalendarDtos.MeetingRequest;
import com.crm.crm_backend.calendar.api.CalendarDtos.PersonBusy;
import com.crm.crm_backend.calendar.api.CalendarDtos.SyncSummary;
import com.crm.crm_backend.calendar.api.CalendarDtos.GoogleStatus;
import com.crm.crm_backend.calendar.api.CalendarDtos.SettingsRequest;
import com.crm.crm_backend.calendar.api.CalendarDtos.SettingsResponse;
import com.crm.crm_backend.calendar.api.CalendarDtos.ShowCalendarRequest;
import com.crm.crm_backend.calendar.application.CalendarEventService;
import com.crm.crm_backend.calendar.application.GoogleMeetingService;
import com.crm.crm_backend.calendar.application.CalendarSettingsService;
import com.crm.crm_backend.calendar.application.GoogleCalendarService;
import com.crm.crm_backend.calendar.application.GoogleCalendarService.CallbackResult;
import com.crm.crm_backend.calendar.application.GoogleConfig;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.validation.Valid;

/** Calendar connections: each person's own Google account, plus practice settings for owner/admin. */
@RestController
@RequestMapping("/api/v1/calendar")
public class CalendarController {

	private final GoogleCalendarService google;
	private final CalendarSettingsService settings;
	private final CalendarEventService events;
	private final GoogleMeetingService meetings;
	private final GoogleConfig config;
	private final GooglePushService push;
	private final CalendarHealthService health;
	private final CrmMeetingService crmMeetings;
	private final TeamMeetingService teamMeetings;
	private final MeetingNotesService meetingNotes;
	private final MicrosoftMeetingService microsoftMeetings;
	private final com.crm.crm_backend.calendar.application.ZoomService zoom;
	private final ObjectMapper json = new ObjectMapper();

	public CalendarController(GoogleCalendarService google, CalendarSettingsService settings, CalendarEventService events,
			GoogleMeetingService meetings, GoogleConfig config, GooglePushService push, CalendarHealthService health,
			CrmMeetingService crmMeetings, TeamMeetingService teamMeetings, MeetingNotesService meetingNotes,
			MicrosoftMeetingService microsoftMeetings, com.crm.crm_backend.calendar.application.ZoomService zoom) {
		this.zoom = zoom;
		this.microsoftMeetings = microsoftMeetings;
		this.meetingNotes = meetingNotes;
		this.teamMeetings = teamMeetings;
		this.crmMeetings = crmMeetings;
		this.push = push;
		this.health = health;
		this.meetings = meetings;
		this.google = google;
		this.settings = settings;
		this.events = events;
		this.config = config;
	}

	@GetMapping("/google/status")
	public GoogleStatus status(@AuthenticationPrincipal UserPrincipal p) {
		return google.status(p);
	}

	/** {@code meet=true} also asks Google for read access to Meet transcripts (AI meeting notes). */
	@GetMapping("/google/oauth/url")
	public AuthorizeResponse authorizeUrl(@AuthenticationPrincipal UserPrincipal p,
			@RequestParam(defaultValue = "false") boolean meet, @RequestParam(defaultValue = "false") boolean mail) {
		return google.authorizeUrl(p, meet, mail);
	}

	/**
	 * Google redirects the sign-in popup here. Public (no Utessa session): the signed {@code state} carries
	 * the practice and user. Replies with a tiny page that tells the Utessa window and closes itself.
	 */
	@GetMapping(value = "/google/oauth/callback", produces = MediaType.TEXT_HTML_VALUE)
	public ResponseEntity<String> callback(
			@RequestParam(required = false) String code,
			@RequestParam(required = false) String state,
			@RequestParam(required = false) String error
	) throws Exception {
		CallbackResult result = google.handleCallback(code, state, error);
		String payload = json.writeValueAsString(Map.of("type", "utessa-google", "ok", result.ok(), "message", result.message()));
		String origin = json.writeValueAsString(config.frontendUrl());
		String page = """
				<!doctype html><html><head><meta charset="utf-8"><title>Google Calendar</title>
				<meta name="viewport" content="width=device-width,initial-scale=1"></head>
				<body style="font-family:system-ui,sans-serif;padding:32px;color:#1B1F4B">
				<h1 style="font-size:18px">%s</h1><p style="color:#555">You can close this window.</p>
				<script>
				(function(){var p=%s;try{if(window.opener&&!window.opener.closed){window.opener.postMessage(p,%s);}}catch(e){}
				setTimeout(function(){window.close();},%d);})();
				</script></body></html>
				""".formatted(HtmlUtils.htmlEscape(result.message()), payload, origin, result.ok() ? 600 : 6000);
		return ResponseEntity.ok()
				.header("Cache-Control", "no-store")
				.header("Referrer-Policy", "no-referrer")
				.header("Content-Security-Policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'")
				.body(page);
	}

	@PostMapping("/google/disconnect")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void disconnect(@AuthenticationPrincipal UserPrincipal p) {
		google.disconnect(p);
	}

	/**
	 * Google's change notice for a push channel. Public (no session): accepted only when the channel exists and its
	 * secret token matches. Google sends no body; the notice only marks the calendar for a quick sync.
	 */
	@PostMapping("/google/push")
	public ResponseEntity<Void> push(
			@RequestHeader(value = "X-Goog-Channel-ID", required = false) String channelId,
			@RequestHeader(value = "X-Goog-Channel-Token", required = false) String channelToken,
			@RequestHeader(value = "X-Goog-Resource-ID", required = false) String resourceId,
			@RequestHeader(value = "X-Goog-Resource-State", required = false) String state,
			@RequestHeader(value = "X-Goog-Message-Number", required = false) String messageNumber) {
		GooglePushService.Result r = push.receive(channelId, channelToken, resourceId, state, messageNumber);
		return ResponseEntity.status(r == GooglePushService.Result.FORBIDDEN ? HttpStatus.FORBIDDEN : HttpStatus.OK).build();
	}

	/** Bell alerts for the signed-in person's Google Calendar (reconnect needed, meetings not saved). */
	@GetMapping("/google/alerts")
	public List<CalendarAlert> alerts(@AuthenticationPrincipal UserPrincipal p) {
		return health.alerts(p);
	}

	/** The last 50 sync runs of the signed-in person's own Google connection. */
	@GetMapping("/google/sync-history")
	public List<SyncLogEntry> syncHistory(@AuthenticationPrincipal UserPrincipal p) {
		return health.syncHistory(p);
	}

	@GetMapping("/google/calendars")
	public List<CalendarResponse> calendars(@AuthenticationPrincipal UserPrincipal p) {
		return google.calendars(p);
	}

	@PostMapping("/google/calendars/refresh")
	public List<CalendarResponse> refreshCalendars(@AuthenticationPrincipal UserPrincipal p) {
		return google.refreshCalendars(p);
	}

	@PutMapping("/google/calendars/{id}")
	public CalendarResponse showCalendar(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@Valid @RequestBody ShowCalendarRequest r) {
		return google.setShown(p, id, r.shown());
	}

	@PostMapping("/google/sync")
	public SyncSummary syncNow(@AuthenticationPrincipal UserPrincipal p, @RequestParam(defaultValue = "0") long maxAgeSeconds) {
		return events.syncNow(p, maxAgeSeconds);
	}

	/** The signed-in person's own events from their shown Google calendars, overlapping [from, to). */
	@GetMapping("/events")
	public List<EventSummary> events(@AuthenticationPrincipal UserPrincipal p,
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to) {
		return events.list(p, from, to);
	}

	@GetMapping("/events/{id}")
	public EventDetail event(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return events.get(p, id);
	}

	/** New meeting in one of the person's Google calendars (optionally with a Google Meet link). */
	@PostMapping("/meetings")
	@ResponseStatus(HttpStatus.CREATED)
	public EventDetail createMeeting(@AuthenticationPrincipal UserPrincipal p, @RequestBody MeetingRequest body) {
		// A Zoom link (when asked for) is made first, then the meeting is saved to Google or Outlook.
		return zoom.create(p, body, b -> b != null && microsoftMeetings.ownsCalendar(p, b.calendarId())
				? microsoftMeetings.create(p, b) : meetings.create(p, b));
	}

	/** Changes a meeting; scope ALL changes every event of a repeating series. */
	@PutMapping("/meetings/{id}")
	public EventDetail updateMeeting(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestParam(defaultValue = "ONE") String scope, @RequestBody MeetingRequest body) {
		boolean outlook = microsoftMeetings.ownsEvent(p, id);
		return zoom.update(p, id, scope, body, b -> outlook ? microsoftMeetings.update(p, id, scope, b) : meetings.update(p, id, scope, b));
	}

	/** Cancels a meeting in Google (and Utessa); scope ALL cancels the whole series. */
	@DeleteMapping("/meetings/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteMeeting(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestParam(defaultValue = "ONE") String scope, @RequestParam(defaultValue = "true") boolean notify) {
		String zoomMeeting = zoom.zoomMeetingOf(p, id, scope);
		if (microsoftMeetings.ownsEvent(p, id)) {
			microsoftMeetings.delete(p, id, scope, notify);
		} else {
			meetings.delete(p, id, scope, notify);
		}
		zoom.afterDelete(p, zoomMeeting, true);
	}

	@PostMapping("/meetings/{id}/retry")
	public EventDetail retryMeeting(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return meetings.retry(p, id);
	}

	/**
	 * Team meetings (phase 6) the person organized or is invited to, overlapping [from, to); kind filters by type.
	 * With projectId: every meeting of that project (needs access to the project).
	 */
	@GetMapping("/meetings/team")
	public List<TeamMeeting> teamMeetings(@AuthenticationPrincipal UserPrincipal p,
			@RequestParam(required = false) String kind, @RequestParam(required = false) UUID projectId,
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to) {
		return teamMeetings.list(p, kind, projectId, from, to);
	}

	/** Meetings linked to a CRM record. kind: patient, opportunity, referral or appointment. */
	@GetMapping("/meetings/linked")
	public List<LinkedMeeting> linkedMeetings(@AuthenticationPrincipal UserPrincipal p, @RequestParam String kind,
			@RequestParam UUID id) {
		return crmMeetings.linked(p, kind, id);
	}

	/** "Add notes": a MEETING activity on the linked records (never sent to Google). */
	@PostMapping("/meetings/{id}/notes")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void meetingNotes(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody MeetingNotesRequest body) {
		crmMeetings.addNotes(p, id, body);
	}

	/** "Add follow-up": a CRM task on the linked records. */
	@PostMapping("/meetings/{id}/follow-up")
	public Map<String, UUID> meetingFollowUp(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody MeetingFollowUpRequest body) {
		return Map.of("taskId", crmMeetings.addFollowUp(p, id, body));
	}

	/* ── AI meeting notes (phase 7) ── */

	@GetMapping("/meetings/{id}/ai-notes")
	public AiNotesView aiNotes(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return meetingNotes.view(p, id);
	}

	/** Looks for Google's transcript now (after the meeting ended). */
	@PostMapping("/meetings/{id}/ai-notes/check")
	public AiNotesView checkAiNotes(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return meetingNotes.checkNow(p, id);
	}

	/** Saves edits to the draft (nothing is sent anywhere). */
	@PutMapping("/meetings/{id}/ai-notes")
	public AiNotesView editAiNotes(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody AiNotesRequest body) {
		return meetingNotes.edit(p, id, body);
	}

	/** Approves the notes: saved to the linked records and ticked action items become tasks. */
	@PostMapping("/meetings/{id}/ai-notes/approve")
	public AiNotesApproved approveAiNotes(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody(required = false) AiNotesRequest body) {
		return meetingNotes.approve(p, id, body);
	}

	@PostMapping("/meetings/{id}/ai-notes/discard")
	public AiNotesView discardAiNotes(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return meetingNotes.discard(p, id);
	}

	/** A Google Meet for a telehealth appointment. */
	@PostMapping("/appointments/{id}/meeting")
	@ResponseStatus(HttpStatus.CREATED)
	public EventDetail appointmentMeeting(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody(required = false) AppointmentMeetingRequest body) {
		return crmMeetings.forAppointment(p, id, body);
	}

	/** Busy times (no titles) of practice members, as Google shares them with the signed-in person. */
	@PostMapping("/freebusy")
	public List<PersonBusy> freeBusy(@AuthenticationPrincipal UserPrincipal p, @RequestBody FreeBusyRequest body) {
		return meetings.freeBusy(p, body);
	}

	@GetMapping("/settings")
	public SettingsResponse settings(@AuthenticationPrincipal UserPrincipal p) {
		return settings.get(p);
	}

	@PutMapping("/settings")
	public SettingsResponse saveSettings(@AuthenticationPrincipal UserPrincipal p, @Valid @RequestBody SettingsRequest r) {
		return settings.update(p, r);
	}
}
