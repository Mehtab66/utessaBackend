package com.crm.crm_backend.calendar.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import com.crm.crm_backend.crm.domain.CrmAuditedEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** An event (or one occurrence of a repeating event) from a shown calendar. Private to the connection's owner. */
@Getter
@Setter
@Entity
@Table(name = "cal_events")
public class CalEvent extends CrmAuditedEntity {

	@Column(name = "connection_id", nullable = false)
	private UUID connectionId;

	@Column(name = "calendar_id", nullable = false)
	private UUID calendarId;

	@Column(name = "provider_event_id", nullable = false, length = 1024)
	private String providerEventId;

	@Column(name = "ical_uid", length = 1024)
	private String icalUid;

	@Column(name = "recurring_event_id", length = 1024)
	private String recurringEventId;

	@Column(name = "original_start_at")
	private Instant originalStartAt;

	private String title;

	@Column(columnDefinition = "TEXT")
	private String description;

	private String location;

	@Column(name = "starts_at", nullable = false)
	private Instant startsAt;

	@Column(name = "ends_at", nullable = false)
	private Instant endsAt;

	@Column(name = "all_day", nullable = false)
	private boolean allDay;

	@Column(name = "start_date")
	private LocalDate startDate;

	@Column(name = "end_date")
	private LocalDate endDate;

	@Column(name = "time_zone")
	private String timeZone;

	@Column(nullable = false)
	private String status = "confirmed";

	private String visibility;

	private String transparency;

	@Column(name = "organizer_email")
	private String organizerEmail;

	@Column(name = "organizer_name")
	private String organizerName;

	@Column(name = "organizer_self", nullable = false)
	private boolean organizerSelf;

	@Column(name = "my_response")
	private String myResponse;

	@Column(name = "html_link", length = 2000)
	private String htmlLink;

	@Column(name = "meet_url")
	private String meetUrl;

	@Column(name = "conference_id")
	private String conferenceId;

	private String etag;

	@Column(name = "provider_updated_at")
	private Instant providerUpdatedAt;

	/** GOOGLE (seen first in Google) or UTESSA (made in Utessa). */
	@Column(nullable = false)
	private String origin = "GOOGLE";

	public static final String ORIGIN_UTESSA = "UTESSA";
	public static final String WRITE_NONE = "NONE";
	public static final String WRITE_PENDING = "PENDING";
	public static final String WRITE_FAILED = "FAILED";
	public static final String ACTION_CREATE = "CREATE";
	public static final String ACTION_UPDATE = "UPDATE";
	public static final String ACTION_DELETE = "DELETE";
	public static final String SCOPE_ONE = "ONE";
	public static final String SCOPE_ALL = "ALL";
	public static final String MEET_NONE = "NONE";
	public static final String MEET_PENDING = "PENDING";
	public static final String MEET_READY = "READY";
	public static final String MEET_FAILED = "FAILED";

	/** NONE, PENDING or FAILED: a change made in Utessa that has not reached Google yet. */
	@Column(name = "write_status", nullable = false)
	private String writeStatus = WRITE_NONE;

	@Column(name = "write_action")
	private String writeAction;

	@Column(name = "write_scope")
	private String writeScope;

	@Column(name = "write_attempts", nullable = false)
	private int writeAttempts;

	@Column(name = "next_write_at")
	private Instant nextWriteAt;

	@Column(name = "write_error", length = 500)
	private String writeError;

	@Column(name = "notify_attendees", nullable = false)
	private boolean notifyAttendees = true;

	@Column(name = "meet_wanted", nullable = false)
	private boolean meetWanted;

	@Column(name = "meet_status", nullable = false)
	private String meetStatus = MEET_NONE;

	@Column(name = "meet_version", nullable = false)
	private int meetVersion;

	@Column(length = 500)
	private String recurrence;

	@Column(name = "reminder_minutes")
	private Integer reminderMinutes;

	@Column(name = "guests_can_modify", nullable = false)
	private boolean guestsCanModify;

	@Column(name = "created_by_user_id")
	private UUID createdByUserId;

	/* ── CRM links (phase 5): only on the organizer's copy made in Utessa ── */

	@Column(name = "patient_id")
	private UUID patientId;

	@Column(name = "opportunity_id")
	private UUID opportunityId;

	@Column(name = "referral_id")
	private UUID referralId;

	@Column(name = "appointment_id")
	private UUID appointmentId;

	/** The real title when Google only sees a neutral one. Never sent to Google. */
	@Column(name = "private_title", length = 500)
	private String privateTitle;

	/** The real details when Google sees none. Never sent to Google. */
	@Column(name = "private_description", columnDefinition = "TEXT")
	private String privateDescription;

	/** ON_FILE or AGREED: how inviting the patient by email was allowed. */
	@Column(name = "patient_invite", length = 10)
	private String patientInvite;

	/* ── Team meetings (phase 6): only on the organizer's copy made in Utessa ── */

	public static final String KIND_TEAM = "TEAM";
	public static final String KIND_ONE_TO_ONE = "ONE_TO_ONE";
	public static final String KIND_MANAGEMENT = "MANAGEMENT";
	public static final String KIND_PROVIDER = "PROVIDER";
	public static final String KIND_PROJECT = "PROJECT";

	/** TEAM, ONE_TO_ONE, MANAGEMENT, PROVIDER or PROJECT; null = a general meeting. */
	@Column(name = "meeting_kind", length = 20)
	private String meetingKind;

	@Column(name = "project_id")
	private UUID projectId;

	/* ── AI meeting notes (phase 7) ── */

	@Column(name = "ai_notes_wanted", nullable = false)
	private boolean aiNotesWanted;

	@Column(name = "transcript_consent_at")
	private Instant transcriptConsentAt;

	@Column(name = "transcript_consent_by")
	private UUID transcriptConsentBy;

	/* ── Zoom (phase 8) ── */

	/** The Zoom join link on this event (made by Utessa, or read from the invite text on sync). */
	@Column(name = "zoom_url", length = 500)
	private String zoomUrl;

	/** Set only when Utessa made the Zoom meeting from this event: Utessa may then change or delete it. */
	@Column(name = "zoom_meeting_id", length = 40)
	private String zoomMeetingId;

	/** The link people use to join: Google Meet or Teams, otherwise Zoom. */
	public String joinUrl() {
		return meetUrl != null ? meetUrl : zoomUrl;
	}

	public boolean hasCrmLink() {
		return patientId != null || opportunityId != null || referralId != null || appointmentId != null;
	}

	/** Waiting to be sent to, or refused by, Google. */
	public boolean hasLocalChange() {
		return !WRITE_NONE.equals(writeStatus);
	}

	/** Google's event id for a Utessa meeting: its UUID without dashes (valid base32hex, so retries can't duplicate). */
	public static String googleIdFor(UUID id) {
		return id.toString().replace("-", "");
	}
}
