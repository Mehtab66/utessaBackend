package com.crm.crm_backend.calendar.domain;

import java.time.Instant;
import java.util.UUID;

import com.crm.crm_backend.crm.domain.CrmAuditedEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/**
 * AI notes for one meeting, made from Google Meet's transcript after the meeting (phase 7). A draft until a person
 * approves it; only approved notes reach records or become tasks. The transcript text is kept only when the practice
 * chose to keep it for some days.
 */
@Getter
@Setter
@Entity
@Table(name = "cal_meeting_notes")
public class CalMeetingNote extends CrmAuditedEntity {

	public static final String WAITING = "WAITING";
	public static final String NO_TRANSCRIPT = "NO_TRANSCRIPT";
	public static final String DRAFT = "DRAFT";
	public static final String APPROVED = "APPROVED";
	public static final String DISCARDED = "DISCARDED";
	public static final String FAILED = "FAILED";

	@Column(name = "event_id", nullable = false)
	private UUID eventId;

	@Column(nullable = false)
	private String status = WAITING;

	@Column(name = "conference_record")
	private String conferenceRecord;

	@Column(name = "transcript_name")
	private String transcriptName;

	@Column(name = "transcript_text", columnDefinition = "TEXT")
	private String transcriptText;

	@Column(name = "transcript_expires_at")
	private Instant transcriptExpiresAt;

	@Column(columnDefinition = "TEXT")
	private String summary;

	/** JSON array of strings. */
	@Column(columnDefinition = "TEXT")
	private String decisions;

	/** JSON array of {title, owner, dueDate}. */
	@Column(name = "action_items", columnDefinition = "TEXT")
	private String actionItems;

	private String model;

	@Column(nullable = false)
	private int checks;

	@Column(name = "next_check_at")
	private Instant nextCheckAt;

	@Column(name = "last_error", length = 500)
	private String lastError;

	@Column(name = "approved_by")
	private UUID approvedBy;

	@Column(name = "approved_at")
	private Instant approvedAt;
}
