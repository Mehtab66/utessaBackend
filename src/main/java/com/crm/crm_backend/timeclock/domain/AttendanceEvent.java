package com.crm.crm_backend.timeclock.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** One attendance point (or points earned back). */
@Getter
@Setter
@Entity
@Table(name = "tc_attendance_events")
public class AttendanceEvent extends TcEntity {

	public static final String LATE = "LATE";
	public static final String LEFT_EARLY = "LEFT_EARLY";
	public static final String NO_SHOW = "NO_SHOW";
	public static final String MISSED_PUNCH = "MISSED_PUNCH";
	public static final String MANUAL = "MANUAL";
	public static final String EARN_BACK = "EARN_BACK";

	@Column(name = "user_id", nullable = false)
	private UUID userId;

	@Column(name = "occurred_on", nullable = false)
	private LocalDate occurredOn;

	@Column(nullable = false, length = 20)
	private String kind;

	@Column(nullable = false)
	private BigDecimal points;

	private Integer minutes;

	@Column(name = "shift_id")
	private UUID shiftId;

	@Column(name = "entry_id")
	private UUID entryId;

	@Column(name = "ref_key", length = 120)
	private String refKey;

	@Column(columnDefinition = "TEXT")
	private String note;

	@Column(nullable = false)
	private boolean automatic = true;

	@Column(name = "created_by_name")
	private String createdByName;

	@Column(nullable = false)
	private boolean excused;

	@Column(name = "excused_by")
	private UUID excusedBy;

	@Column(name = "excused_by_name")
	private String excusedByName;

	@Column(name = "excused_at")
	private Instant excusedAt;

	@Column(name = "excuse_note", columnDefinition = "TEXT")
	private String excuseNote;

	/** Counts toward someone's points today. */
	public boolean counts(LocalDate today, int expireDays) {
		return !excused && occurredOn.isAfter(today.minusDays(expireDays));
	}
}
