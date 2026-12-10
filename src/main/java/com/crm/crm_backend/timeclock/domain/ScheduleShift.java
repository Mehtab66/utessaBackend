package com.crm.crm_backend.timeclock.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A planned shift. Punches are compared against it (late, left early, no-show). */
@Getter
@Setter
@Entity
@Table(name = "tc_schedule_shifts")
public class ScheduleShift extends TcEntity {

	@Column(name = "user_id", nullable = false)
	private UUID userId;

	@Column(name = "starts_at", nullable = false)
	private Instant startsAt;

	@Column(name = "ends_at", nullable = false)
	private Instant endsAt;

	@Column(columnDefinition = "TEXT")
	private String note;

	@Column(name = "created_by")
	private UUID createdBy;

	/** DRAFT shifts are only seen by managers until published. */
	@Column(nullable = false, length = 20)
	private String status = PUBLISHED;

	/** The repeating pattern that made this shift, if any. */
	@Column(name = "pattern_id")
	private UUID patternId;

	/** Changed by hand after a pattern made it (so pattern edits leave it alone). */
	@Column(nullable = false)
	private boolean edited;

	public static final String DRAFT = "DRAFT";
	public static final String PUBLISHED = "PUBLISHED";

	public boolean isPublished() {
		return PUBLISHED.equals(status);
	}
}
