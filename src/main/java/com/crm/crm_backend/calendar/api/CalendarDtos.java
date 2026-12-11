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
			String redirectUri) {
	}

	public record AuthorizeResponse(String url) {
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
			/** RECONNECT or NOT_SAVED. */
			String kind, String title, String detail, String link, Instant at) {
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
			boolean linked) {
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
			Boolean patientAgreedToEmail) {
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
			Boolean baaConfirmed) {
	}

	public record ConnectedPerson(UUID userId, String name, String accountEmail, boolean workspaceAccount,
			String status, Instant connectedAt) {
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
			Instant baaConfirmedAt, String baaConfirmedByName) {
	}
}
