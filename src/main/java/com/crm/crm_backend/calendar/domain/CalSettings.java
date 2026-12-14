package com.crm.crm_backend.calendar.domain;

import java.util.UUID;

import com.crm.crm_backend.crm.domain.CrmAuditedEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** Practice-wide calendar settings. No row means the defaults. */
@Getter
@Setter
@Entity
@Table(name = "cal_settings")
public class CalSettings extends CrmAuditedEntity {

	/** When off, nobody in the practice can connect a Google account. */
	@Column(name = "google_enabled", nullable = false)
	private boolean googleEnabled = true;

	@Column(name = "updated_by_user_id")
	private UUID updatedByUserId;

	/** Patient meetings need a Google Workspace account (not personal Gmail). */
	@Column(name = "patient_workspace_only", nullable = false)
	private boolean patientWorkspaceOnly = true;

	/** Google sees a neutral title and no details for patient meetings. */
	@Column(name = "patient_neutral_titles", nullable = false)
	private boolean patientNeutralTitles = true;

	/** The practice confirmed it has signed Google's BAA. Patient meetings need this. */
	@Column(name = "baa_confirmed_at")
	private java.time.Instant baaConfirmedAt;

	@Column(name = "baa_confirmed_by")
	private UUID baaConfirmedBy;

	/* ── AI meeting notes (phase 7) ── */

	@Column(name = "ai_notes_enabled", nullable = false)
	private boolean aiNotesEnabled;

	/** The practice confirmed it signed a BAA with the AI provider (Anthropic). */
	@Column(name = "ai_baa_confirmed_at")
	private java.time.Instant aiBaaConfirmedAt;

	@Column(name = "ai_baa_confirmed_by")
	private UUID aiBaaConfirmedBy;

	/** Patient meetings may get AI notes (with the patient's consent on the meeting). */
	@Column(name = "ai_patient_meetings", nullable = false)
	private boolean aiPatientMeetings;

	/** Days the transcript text is kept after the notes are made; 0 = never kept. */
	@Column(name = "transcript_keep_days", nullable = false)
	private int transcriptKeepDays;

	/* ── Other calendar providers (phase 8) ── */

	/** When off, nobody in the practice can connect a Microsoft 365 / Outlook calendar. */
	@Column(name = "microsoft_enabled", nullable = false)
	private boolean microsoftEnabled = true;

	/** When off, nobody in the practice can connect Zoom. */
	@Column(name = "zoom_enabled", nullable = false)
	private boolean zoomEnabled = true;
}
