package com.crm.crm_backend.timeclock.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A request to fix the times of a shift, or to add a missing one. */
@Getter
@Setter
@Entity
@Table(name = "tc_entry_fixes")
public class EntryFix extends TcEntity {

	public static final String PENDING = "PENDING";
	public static final String APPROVED = "APPROVED";
	public static final String DENIED = "DENIED";
	public static final String CANCELLED = "CANCELLED";

	@Column(name = "user_id", nullable = false)
	private UUID userId;

	@Column(name = "entry_id")
	private UUID entryId;

	@Column(name = "clock_in", nullable = false)
	private Instant clockIn;

	@Column(name = "clock_out", nullable = false)
	private Instant clockOut;

	@Column(name = "break_minutes", nullable = false)
	private int breakMinutes;

	@Column(nullable = false, columnDefinition = "TEXT")
	private String reason;

	@Column(nullable = false, length = 20)
	private String status;

	@Column(name = "decided_by")
	private UUID decidedBy;

	@Column(name = "decided_by_name")
	private String decidedByName;

	@Column(name = "decided_at")
	private Instant decidedAt;

	@Column(name = "decision_note", columnDefinition = "TEXT")
	private String decisionNote;
}
