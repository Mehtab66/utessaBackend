package com.crm.crm_backend.timeclock.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A practice's pay period, overtime and rounding rules. */
@Getter
@Setter
@Entity
@Table(name = "tc_settings")
public class TcSettings {

	@Id
	@Column(name = "organization_id")
	private UUID organizationId;

	@Column(nullable = false)
	private String timezone = "America/New_York";

	@Column(name = "pay_period", nullable = false)
	private String payPeriod = "BIWEEKLY";

	@Column(name = "period_anchor", nullable = false)
	private LocalDate periodAnchor;

	@Column(name = "week_start", nullable = false)
	private String weekStart = "MONDAY";

	@Column(name = "daily_ot_hours")
	private BigDecimal dailyOtHours;

	@Column(name = "weekly_ot_hours")
	private BigDecimal weeklyOtHours = BigDecimal.valueOf(40);

	@Column(name = "rounding_minutes", nullable = false)
	private int roundingMinutes;

	@Column(name = "allow_manual_entries", nullable = false)
	private boolean allowManualEntries = true;

	@Column(name = "rest_break_minutes", nullable = false)
	private int restBreakMinutes = 10;

	@Column(name = "rest_break_paid", nullable = false)
	private boolean restBreakPaid = true;

	@Column(name = "meal_break_minutes", nullable = false)
	private int mealBreakMinutes = 30;

	/** Ask about a meal break at clock-out when the shift is longer than this; null = never ask. */
	@Column(name = "meal_break_after_hours")
	private BigDecimal mealBreakAfterHours = BigDecimal.valueOf(6);

	/** Close a forgotten shift after this many hours; null = never. */
	@Column(name = "auto_clock_out_hours")
	private BigDecimal autoClockOutHours = BigDecimal.valueOf(12);

	@Column(name = "ot_multiplier", nullable = false)
	private BigDecimal otMultiplier = new BigDecimal("1.5");

	@Column(name = "late_grace_minutes", nullable = false)
	private int lateGraceMinutes = 5;

	/** How early staff may clock in before a scheduled shift; null = any time. */
	@Column(name = "early_clock_in_minutes")
	private Integer earlyClockInMinutes;

	@Column(name = "track_balances", nullable = false)
	private boolean trackBalances;

	@Column(name = "pto_accrual_per_hours")
	private BigDecimal ptoAccrualPerHours;

	@Column(name = "pto_cap_hours")
	private BigDecimal ptoCapHours;

	@Column(name = "sick_accrual_per_hours")
	private BigDecimal sickAccrualPerHours = BigDecimal.valueOf(30);

	@Column(name = "sick_cap_hours")
	private BigDecimal sickCapHours = BigDecimal.valueOf(40);

	@Column(name = "email_alerts", nullable = false)
	private boolean emailAlerts = true;

	/** Approve time off requests that pass every rule, without a manager. */
	@Column(name = "auto_approve_pto", nullable = false)
	private boolean autoApprovePto;

	/** Most people off on one day; null = no limit. */
	@Column(name = "max_off_per_day")
	private Integer maxOffPerDay;

	/** Vacation and personal time off must be asked this many days ahead; null = any time. */
	@Column(name = "min_notice_days")
	private Integer minNoticeDays;

	/** Approved time off removes the person's scheduled shifts on those days. */
	@Column(name = "remove_shifts_on_time_off", nullable = false)
	private boolean removeShiftsOnTimeOff = true;

	/** How many weeks ahead repeating patterns fill the schedule. */
	@Column(name = "schedule_weeks_ahead", nullable = false)
	private int scheduleWeeksAhead = 2;

	/** Shifts made by patterns are published right away (else they wait as drafts). */
	@Column(name = "publish_pattern_shifts", nullable = false)
	private boolean publishPatternShifts = true;

	/** Pick-ups and give-aways that pass every check are approved without a manager. */
	@Column(name = "auto_approve_trades", nullable = false)
	private boolean autoApproveTrades = true;

	/** Approved time off turns the person's shift into an open shift (instead of removing it). */
	@Column(name = "open_shift_on_time_off", nullable = false)
	private boolean openShiftOnTimeOff = true;

	/** Least hours between two shifts for one person; null = no check. */
	@Column(name = "min_rest_hours")
	private Integer minRestHours;

	/** Staffing rule: one person on shift per this many appointments; null = no check. */
	@Column(name = "appointments_per_staff")
	private Integer appointmentsPerStaff;

	/* ── Timesheets and payroll (Phase 3) ── */

	@Column(name = "auto_submit_timesheets", nullable = false)
	private boolean autoSubmitTimesheets = true;

	@Column(name = "auto_approve_timesheets", nullable = false)
	private boolean autoApproveTimesheets = true;

	@Column(name = "timesheet_grace_hours", nullable = false)
	private int timesheetGraceHours = 24;

	@Column(name = "auto_apply_fixes", nullable = false)
	private boolean autoApplyFixes = true;

	/** Double time after this many hours in a day; null = no double time. */
	@Column(name = "daily_dt_hours")
	private BigDecimal dailyDtHours;

	@Column(name = "dt_multiplier", nullable = false)
	private BigDecimal dtMultiplier = new BigDecimal("2.00");

	/** Warn this many hours before someone reaches weekly overtime; null = off. */
	@Column(name = "ot_warning_hours")
	private BigDecimal otWarningHours = BigDecimal.valueOf(4);

	@Column(name = "weekly_summary", nullable = false)
	private boolean weeklySummary = true;

	@Column(name = "auto_close_periods", nullable = false)
	private boolean autoClosePeriods = true;

	@Column(name = "payroll_format", nullable = false, length = 20)
	private String payrollFormat = "GENERIC";

	/** Owners clock in and are part of schedules, timesheets and payroll. Off: they only manage. */
	@Column(name = "owner_tracks_time", nullable = false)
	private boolean ownerTracksTime;

	/* ── Attendance points (Phase 4) ── */

	@Column(name = "attendance_enabled", nullable = false)
	private boolean attendanceEnabled = true;

	/** Points are only counted from this day on (no points for the time before it was turned on). */
	@Column(name = "attendance_since")
	private java.time.LocalDate attendanceSince;

	@Column(name = "late_points", nullable = false)
	private BigDecimal latePoints = new BigDecimal("0.5");

	@Column(name = "left_early_points", nullable = false)
	private BigDecimal leftEarlyPoints = new BigDecimal("0.5");

	@Column(name = "no_show_points", nullable = false)
	private BigDecimal noShowPoints = new BigDecimal("2");

	@Column(name = "missed_punch_points", nullable = false)
	private BigDecimal missedPunchPoints = new BigDecimal("0.25");

	@Column(name = "points_expire_days", nullable = false)
	private int pointsExpireDays = 90;

	/** Clean days needed to earn points back; null = off. */
	@Column(name = "earn_back_days")
	private Integer earnBackDays = 30;

	@Column(name = "earn_back_points", nullable = false)
	private BigDecimal earnBackPoints = new BigDecimal("0.5");

	@Column(name = "attendance_tell_staff", nullable = false)
	private boolean attendanceTellStaff = true;

	@org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
	@Column(name = "attendance_steps", columnDefinition = "jsonb", nullable = false)
	private java.util.List<AttendanceStep> attendanceSteps = new java.util.ArrayList<>(AttendanceStep.DEFAULTS);

	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	@PrePersist
	@PreUpdate
	void touch() {
		updatedAt = Instant.now();
	}
}
