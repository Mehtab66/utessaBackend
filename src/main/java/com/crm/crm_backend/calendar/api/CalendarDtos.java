package com.crm.crm_backend.calendar.api;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import jakarta.validation.constraints.NotNull;

/** Request and response shapes for /api/v1/calendar. Tokens never appear here. */
public final class CalendarDtos {

	private CalendarDtos() {
	}

	public record GoogleStatus(
			/** The server has Google credentials. */
			boolean configured,
			/** The practice allows Google connections. */
			boolean allowed,
			boolean connected,
			/** NOT_CONNECTED, CONNECTED or NEEDS_RECONNECT. */
			String status,
			String accountEmail,
			String accountName,
			/** True for a Google Workspace account, false for a personal Google account. */
			boolean workspaceAccount,
			String hostedDomain,
			String timeZone,
			Instant connectedAt,
			String lastError,
			/** The person's Utessa login email, which is suggested to Google. */
			String loginEmail,
			/** Oldest successful sync among shown calendars, or null. */
			Instant lastSyncedAt,
			/** First sync error among shown calendars, or null. */
			String syncError,
			/** Shown to owners/admins only, to help with Google Cloud setup. */
			String redirectUri,
			/** Phase 7: the person allowed Utessa to read their Meet transcripts. */
			boolean meetTranscripts,
			/** Phase 7: the practice turned on AI meeting notes (both BAAs confirmed). */
			boolean aiNotesEnabled,
			/** Phase 7: patient meetings may get AI notes (with the patient's consent). */
			boolean aiPatientMeetings) {
	}

	public record AuthorizeResponse(String url) {
	}

	/** The signed-in person's Microsoft 365 / Outlook connection (phase 8). */
	public record MicrosoftStatus(boolean configured, boolean allowed, boolean connected,
			/** NOT_CONNECTED, CONNECTED or NEEDS_RECONNECT. */
			String status, String accountEmail, String accountName, Instant connectedAt, String lastError,
			Instant lastSyncedAt, String syncError,
			/** Shown to owners/admins only, for the Microsoft Entra app setup. */
			String redirectUri) {
	}

	/** The signed-in person's Zoom connection (video links only, no calendar). */
	public record ZoomStatus(boolean configured, boolean allowed, boolean connected,
			/** NOT_CONNECTED, CONNECTED or NEEDS_RECONNECT. */
			String status, String accountEmail, String accountName, Instant connectedAt, String lastError,
			/** Shown to owners/admins only, for the Zoom app setup. */
			String redirectUri) {
	}

	public record CalendarResponse(UUID id, String name, String color, String accessRole, boolean primary,
			boolean shown, String timeZone,
			/** NOT_SYNCED, OK or ERROR. */
			String syncStatus, Instant lastSyncedAt, String lastSyncError,
			/** Google sends change notices for this calendar (a live push channel). */
			boolean liveUpdates,
			/** Why live updates could not be turned on, or null. */
			String liveUpdatesError) {
	}

	/** One sync run, for the Sync history panel. Counts and errors only, never event titles. */
	public record SyncLogEntry(UUID id, Instant at, String calendarName,
			/** IN (from Google) or OUT (to Google). */
			String direction, String action, String result, int changed, int removed, String error, Integer durationMs) {
	}

	/** A calendar alert for the bell. Worked out from the current state, so it clears itself once fixed. */
	public record CalendarAlert(String id,
			/** RECONNECT, NOT_SAVED, STARTING (a meeting starts soon) or AI_NOTES (notes ready to review). */
			String kind, String title, String detail, String link, Instant at,
			/** STARTING: the video call to join, or null. */
			String joinUrl) {

		public CalendarAlert(String id, String kind, String title, String detail, String link, Instant at) {
			this(id, kind, title, detail, link, at, null);
		}
	}

	/** A team meeting in the Team meetings list (phase 6). Visible to its organizer and its practice attendees. */
	public record TeamMeeting(UUID id, String title, String kind, UUID projectId, String projectName, Instant startsAt,
			Instant endsAt, boolean allDay, LocalDate startDate, String meetUrl, String provider, String organizerName,
			boolean mine, int guestCount, String status, String writeStatus,
			/** Phase 7: where the AI notes stand (null = none asked for). */
			String aiNotesStatus) {
	}

	/** One event in a list view (no description or guest list). */
	public record EventSummary(UUID id, UUID calendarId, String calendarName, String color, String title,
			Instant startsAt, Instant endsAt, boolean allDay, LocalDate startDate, LocalDate endDate, String timeZone,
			String location, String meetUrl, String status, String myResponse, String organizerName,
			String organizerEmail, boolean organizerSelf, int guestCount, boolean recurring, boolean busy,
			boolean privateEvent, String htmlLink,
			/** The signed-in person may change or cancel this meeting from Utessa (Google's organizer / guest rules). */
			boolean canEdit,
			/** NONE, PENDING (waiting to reach Google) or FAILED. */
			String writeStatus, String writeError,
			/** NONE, PENDING, READY or FAILED. */
			String meetStatus, Integer reminderMinutes, String origin,
			/** Linked to a CRM record (patient meeting). */
			boolean linked,
			/** Phase 6: the team meeting kind, or null. */
			String kind, UUID projectId,
			/** GOOGLE or MICROSOFT: whose calendar the event is in. */
			String provider,
			/** Phase 7: AI notes were asked for; and where they stand (null, WAITING, DRAFT, APPROVED...). */
			boolean aiNotes, String aiNotesStatus,
			/** The video call on the event: MEET, TEAMS, ZOOM, or null. meetUrl is its join link. */
			String video) {
	}

	public record Attendee(String email, String name, String response, boolean optional, boolean organizer,
			boolean self) {
	}

	/** Full event: summary plus plain-text description and guests. */
	public record EventDetail(EventSummary event, String description, List<Attendee> attendees,
			/** CRM links, or null when there are none or you can't open the linked records. */
			MeetingCrm crm) {
	}

	public record AttendeeInput(String email, boolean optional) {
	}

	/** How a new meeting repeats: DAILY, WEEKDAYS, WEEKLY or MONTHLY; ends on a date or after a count (or never). */
	public record RepeatInput(String frequency, Integer interval, LocalDate until, Integer count) {
	}

	/**
	 * A meeting to create or change. Timed meetings use local {@code start}/{@code end} in {@code timeZone};
	 * all-day meetings use {@code startDate}..{@code endDate} (both days included).
	 */
	public record MeetingRequest(UUID calendarId, String title, String description, String location, boolean allDay,
			LocalDateTime start, LocalDateTime end, LocalDate startDate, LocalDate endDate, String timeZone,
			List<AttendeeInput> attendees, boolean meet, Boolean notifyGuests, RepeatInput repeat, Integer reminderMinutes,
			/** CRM records this meeting belongs to (phase 5); null = none. */
			MeetingLinks links,
			/** Staff ticked "the patient agreed to an email invite" (needed when no email consent is on file). */
			Boolean patientAgreedToEmail,
			/** Phase 6: TEAM, ONE_TO_ONE, MANAGEMENT, PROVIDER or PROJECT; null = a general meeting. */
			String kind,
			/** The project of a PROJECT meeting. */
			UUID projectId,
			/** Phase 7: make AI notes from Google's transcript after the meeting. Null = leave as it is. */
			Boolean aiNotes,
			/** Phase 7: the patient agreed to the meeting being transcribed (patient meetings only). */
			Boolean transcriptConsent,
			/** Zoom link instead of Google Meet / Teams (made with the person's own Zoom account). Null = leave as it is. */
			Boolean zoom) {

		/** The phase 5 shape (no team kind, no AI notes). */
		public MeetingRequest(UUID calendarId, String title, String description, String location, boolean allDay,
				LocalDateTime start, LocalDateTime end, LocalDate startDate, LocalDate endDate, String timeZone,
				List<AttendeeInput> attendees, boolean meet, Boolean notifyGuests, RepeatInput repeat, Integer reminderMinutes,
				MeetingLinks links, Boolean patientAgreedToEmail) {
			this(calendarId, title, description, location, allDay, start, end, startDate, endDate, timeZone, attendees, meet,
					notifyGuests, repeat, reminderMinutes, links, patientAgreedToEmail, null, null, null, null, null);
		}

		/** The same request with another video choice and description (used when a Zoom link is added). */
		public MeetingRequest withVideo(boolean withMeet, String newDescription) {
			return new MeetingRequest(calendarId, title, newDescription, location, allDay, start, end, startDate, endDate,
					timeZone, attendees, withMeet, notifyGuests, repeat, reminderMinutes, links, patientAgreedToEmail, kind,
					projectId, aiNotes, transcriptConsent, zoom);
		}
	}

	/** CRM records a meeting is linked to. Any link makes it a patient meeting (every CRM record is about a patient). */
	public record MeetingLinks(UUID patientId, UUID opportunityId, UUID referralId, UUID appointmentId) {
	}

	/** The CRM side of a meeting, shown only to people who can open every linked record. */
	public record MeetingCrm(UUID patientId, String patientName, String patientEmail, boolean patientEmailConsent,
			boolean patientDoNotContact, UUID opportunityId, String opportunityName, UUID referralId, String referralLabel,
			UUID appointmentId, String appointmentLabel,
			/** Google sees a neutral title and no details. */
			boolean neutralTitle,
			/** ON_FILE or AGREED when the patient was invited by email. */
			String patientInvite) {
	}

	/** A meeting on a CRM record's Meetings list (from anyone's calendar in the practice). */
	public record LinkedMeeting(UUID id, String title, Instant startsAt, Instant endsAt, boolean allDay, LocalDate startDate,
			String meetUrl, String organizerName, String organizerEmail, boolean mine, String status, String writeStatus,
			UUID patientId, UUID opportunityId, UUID referralId, UUID appointmentId) {
	}

	public record MeetingNotesRequest(String text) {
	}

	public record MeetingFollowUpRequest(String title, Instant dueAt) {
	}

	/** A Google Meet for a telehealth appointment. */
	public record AppointmentMeetingRequest(boolean invitePatient, Boolean patientAgreedToEmail) {
	}

	public record FreeBusyRequest(List<UUID> userIds, Instant from, Instant to) {
	}

	public record Busy(Instant start, Instant end) {
	}

	/** Busy blocks only (never titles). {@code note} explains when Google would not share them. */
	public record PersonBusy(UUID userId, String name, String email, List<Busy> busy, String note) {
	}

	/** Result of "Sync now". */
	public record SyncSummary(int calendars, int changed, int removed, int failed, List<String> errors,
			Instant lastSyncedAt) {
	}

	public record ShowCalendarRequest(@NotNull Boolean shown) {
	}

	/** Null fields (other than googleEnabled) are left as they are. */
	public record SettingsRequest(@NotNull Boolean googleEnabled, Boolean patientWorkspaceOnly, Boolean patientNeutralTitles,
			Boolean baaConfirmed,
			/* phase 7 */ Boolean aiNotesEnabled, Boolean aiBaaConfirmed, Boolean aiPatientMeetings, Integer transcriptKeepDays,
			/* phase 8 */ Boolean microsoftEnabled, Boolean zoomEnabled) {

		public SettingsRequest(Boolean googleEnabled, Boolean patientWorkspaceOnly, Boolean patientNeutralTitles, Boolean baaConfirmed) {
			this(googleEnabled, patientWorkspaceOnly, patientNeutralTitles, baaConfirmed, null, null, null, null, null, null);
		}
	}

	public record ConnectedPerson(UUID userId, String name, String accountEmail, boolean workspaceAccount,
			String status, Instant connectedAt,
			/** GOOGLE, MICROSOFT or ZOOM. */
			String provider) {
	}

	public record AuditRow(UUID id, String actorName, String subjectName, String action, String detail, Instant at) {
	}

	/** Owner/admin view of the practice's calendar settings. */
	public record SettingsResponse(boolean configured, boolean googleEnabled, List<ConnectedPerson> people,
			List<AuditRow> history, String redirectUri,
			/** Patient meetings need a Google Workspace account. */
			boolean patientWorkspaceOnly,
			/** Google sees a neutral title and no details for patient meetings. */
			boolean patientNeutralTitles,
			/** When the practice confirmed it signed Google's BAA (null = not confirmed: patient meetings blocked). */
			Instant baaConfirmedAt, String baaConfirmedByName,
			/** Phase 7: an AI key is set on the server. */
			boolean aiConfigured, boolean aiNotesEnabled, Instant aiBaaConfirmedAt, String aiBaaConfirmedByName,
			boolean aiPatientMeetings, int transcriptKeepDays,
			/** Phase 8: Microsoft 365 credentials are set on the server, and the practice allows Microsoft connections. */
			boolean microsoftConfigured, boolean microsoftEnabled, String microsoftRedirectUri,
			/** Zoom credentials are set on the server, and the practice allows Zoom. */
			boolean zoomConfigured, boolean zoomEnabled, String zoomRedirectUri) {
	}

	/* ── AI meeting notes (phase 7) ── */

	/** One action item in AI notes. On approval, create = make a task for it (assigned to assigneeUserId). */
	public record ActionItem(String title, String owner, LocalDate dueDate, UUID assigneeUserId, Boolean create) {
	}

	/** The AI notes of a meeting. Drafts are seen only by the organizer. */
	public record AiNotesView(UUID eventId,
			/** null (none asked for), WAITING, NO_TRANSCRIPT, DRAFT, APPROVED, DISCARDED or FAILED. */
			String status, String summary, List<String> decisions, List<ActionItem> actionItems, String error,
			Instant updatedAt, String approvedByName, Instant approvedAt,
			/** Where approved notes and tasks go: CRM (linked records), PROJECT or WORKSPACE (My work). */
			String destination,
			/** The transcript text is still kept (practice setting). */
			boolean transcriptKept, String model) {
	}

	/** Edits to a draft, or what is approved. */
	public record AiNotesRequest(String summary, List<String> decisions, List<ActionItem> actionItems) {
	}

	/** What approval did. */
	public record AiNotesApproved(AiNotesView notes, int tasksCreated, boolean notesSaved) {
	}
}
