package com.crm.crm_backend.timeclock.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** One shift: clock in → clock out, with its breaks. Open while {@code clockOut} is null. */
@Getter
@Setter
@Entity
@Table(name = "tc_entries")
public class TimeEntry extends TcEntity {

	public static final String WEB = "WEB";
	public static final String MANUAL = "MANUAL";

	@Column(name = "user_id", nullable = false)
	private UUID userId;

	@Column(name = "clock_in", nullable = false)
	private Instant clockIn;

	@Column(name = "clock_out")
	private Instant clockOut;

	public static final String REST = "REST";
	public static final String MEAL = "MEAL";

	/** Finished UNPAID breaks, in minutes (taken off pay). */
	@Column(name = "break_minutes", nullable = false)
	private int breakMinutes;

	/** Finished PAID rest breaks, in minutes (count as worked time). */
	@Column(name = "paid_break_minutes", nullable = false)
	private int paidBreakMinutes;

	/** Start of the break in progress, if any. */
	@Column(name = "break_started_at")
	private Instant breakStartedAt;

	/** REST or MEAL while a break is running. */
	@Column(name = "break_type")
	private String breakType;

	@Column(name = "meal_taken", nullable = false)
	private boolean mealTaken;

	/** The person said they worked through their meal break. */
	@Column(name = "meal_waived", nullable = false)
	private boolean mealWaived;

	/** Rest break minutes past the planned length (unpaid). */
	@Column(name = "break_over_minutes", nullable = false)
	private int breakOverMinutes;

	/** Clocked out by the system after the practice's limit. */
	@Column(name = "auto_closed", nullable = false)
	private boolean autoClosed;

	@Column(columnDefinition = "TEXT")
	private String note;

	@Column(nullable = false)
	private String source = WEB;

	@Column(nullable = false)
	private boolean edited;

	@Column(name = "created_by")
	private UUID createdBy;

	@Column(name = "updated_by")
	private UUID updatedBy;

	public boolean isOpen() {
		return clockOut == null;
	}

	public boolean isOnBreak() {
		return isOpen() && breakStartedAt != null;
	}

	/** Minutes of the break running at {@code now} (0 when not on a break). */
	public long runningBreakMinutes(Instant now) {
		return breakStartedAt == null ? 0 : Math.max(0, Duration.between(breakStartedAt, now).toMinutes());
	}

	/** Unpaid break minutes including a break still running at {@code now}. */
	public long unpaidBreakMinutesAt(Instant now, int restMinutes, boolean restPaid) {
		long running = runningBreakMinutes(now);
		if (running > 0 && REST.equals(breakType) && restPaid) {
			running = Math.max(0, running - restMinutes);
		}
		return breakMinutes + running;
	}

	/** Paid break minutes including a paid rest break still running at {@code now}. */
	public long paidBreakMinutesAt(Instant now, int restMinutes, boolean restPaid) {
		long running = runningBreakMinutes(now);
		long paid = running > 0 && REST.equals(breakType) && restPaid ? Math.min(running, restMinutes) : 0;
		return paidBreakMinutes + paid;
	}
}
