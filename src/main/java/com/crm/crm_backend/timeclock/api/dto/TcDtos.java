package com.crm.crm_backend.timeclock.api.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Request and response shapes for the Time Clock API. Durations are whole minutes. */
public final class TcDtos {

	private TcDtos() {
	}

	/* ── People ─────────────────────────────────────────────────────── */

	/** role is the built-in role (rules use it); roleName is the name the practice shows, added roles included. */
	public record Member(UUID userId, String name, String email, String role, String roleName) {
	}

	/* ── Shifts ─────────────────────────────────────────────────────── */

	public record EntryView(
			UUID id,
			UUID userId,
			String userName,
			LocalDate workDate,
			Instant clockIn,
			Instant clockOut,
			long breakMinutes,          // unpaid
			long paidBreakMinutes,
			Instant onBreakSince,
			String breakType,           // REST | MEAL while on a break
			long workedMinutes,
			String note,
			String source,
			boolean edited,
			boolean locked,
			boolean mealTaken,
			boolean mealWaived,
			int breakOverMinutes,
			boolean autoClosed,
			Instant scheduledStart,
			Instant scheduledEnd,
			long lateMinutes,
			long leftEarlyMinutes
	) {
	}

	/** mealBreak at clock-out: TAKEN (forgot to press it: take it off) or WAIVED (worked through it). */
	public record PunchRequest(String note, String mealBreak) {
	}

	public record BreakRequest(String type) {
	}

	/** Add or correct a shift. {@code userId} null = yourself. {@code reason} is kept in the audit trail. */
	public record EntryRequest(
			UUID userId,
			Instant clockIn,
			Instant clockOut,
			Integer breakMinutes,
			Integer paidBreakMinutes,
			String note,
			String reason
	) {
	}

	public record AuditView(String action, String summary, String reason, String actorName, Instant at) {
	}

	/* ── My status ──────────────────────────────────────────────────── */

	public record StatusView(
			String state,               // OUT | IN | BREAK
			Instant since,
			EntryView current,
			long todayMinutes,
			long weekMinutes,
			long weekOvertimeMinutes,
			LocalDate periodStart,
			LocalDate periodEnd,
			long periodMinutes,
			String timesheetStatus,
			List<EntryView> today,
			String timezone,
			boolean manualEntriesAllowed,
			String breakType,
			int restBreakMinutes,
			boolean restBreakPaid,
			int mealBreakMinutes,
			boolean mealCheckNeeded,
			List<ShiftView> schedule,   // today's and the next scheduled shifts
			Instant earliestClockIn     // null = can clock in now
	) {
	}

	/* ── Timesheets ─────────────────────────────────────────────────── */

	public record Totals(
			long workedMinutes,
			long regularMinutes,
			long overtimeMinutes,
			long breakMinutes,
			long ptoMinutes,
			long paidMinutes,
			long paidBreakMinutes,
			long scheduledMinutes,
			long doubleTimeMinutes      // hours past the daily double-time limit (not part of overtimeMinutes)
	) {
		public static final Totals ZERO = new Totals(0, 0, 0, 0, 0, 0, 0, 0, 0);

		public Totals(long workedMinutes, long regularMinutes, long overtimeMinutes, long breakMinutes, long ptoMinutes,
				long paidMinutes, long paidBreakMinutes, long scheduledMinutes) {
			this(workedMinutes, regularMinutes, overtimeMinutes, breakMinutes, ptoMinutes, paidMinutes, paidBreakMinutes,
					scheduledMinutes, 0);
		}

		/** Worked time that is paid: regular + overtime + double time. */
		public long workPaidMinutes() {
			return regularMinutes + overtimeMinutes + doubleTimeMinutes;
		}

		public Totals plus(Totals o) {
			return new Totals(workedMinutes + o.workedMinutes, regularMinutes + o.regularMinutes,
					overtimeMinutes + o.overtimeMinutes, breakMinutes + o.breakMinutes,
					ptoMinutes + o.ptoMinutes, paidMinutes + o.paidMinutes, paidBreakMinutes + o.paidBreakMinutes,
					scheduledMinutes + o.scheduledMinutes, doubleTimeMinutes + o.doubleTimeMinutes);
		}
	}

	public record DayView(
			LocalDate date,
			long workedMinutes,
			long regularMinutes,
			long overtimeMinutes,
			long breakMinutes,
			long ptoMinutes,
			List<String> timeOff,
			List<EntryView> entries,
			long paidBreakMinutes,
			long scheduledMinutes,
			List<ShiftView> scheduled,
			boolean noShow,
			long doubleTimeMinutes
	) {
		public DayView(LocalDate date, long workedMinutes, long regularMinutes, long overtimeMinutes, long breakMinutes,
				long ptoMinutes, List<String> timeOff, List<EntryView> entries, long paidBreakMinutes, long scheduledMinutes,
				List<ShiftView> scheduled, boolean noShow) {
			this(date, workedMinutes, regularMinutes, overtimeMinutes, breakMinutes, ptoMinutes, timeOff, entries,
					paidBreakMinutes, scheduledMinutes, scheduled, noShow, 0);
		}
	}

	public record TimesheetView(
			UUID id,
			UUID userId,
			String userName,
			LocalDate periodStart,
			LocalDate periodEnd,
			String status,              // OPEN | SUBMITTED | APPROVED | REJECTED
			String note,
			Instant submittedAt,
			Instant decidedAt,
			String decidedByName,
			List<DayView> days,
			Totals totals,
			boolean hasOpenEntry,
			boolean canEdit,
			boolean canSubmit,
			boolean canDecide,
			boolean self,
			LocalDate previousStart,
			LocalDate nextStart,
			Flags flags,
			boolean autoDecided,
			List<String> issues,
			List<com.crm.crm_backend.timeclock.api.dto.PayrollDtos.FixView> fixes,
			boolean periodClosed,
			boolean canAskFix
	) {
	}

	public record SubmitRequest(LocalDate periodStart, String note) {
	}

	public record DecisionRequest(UUID userId, LocalDate periodStart, String note) {
	}

	public record TeamPeriodRow(
			UUID userId,
			String name,
			String role,
			String roleName,
			String status,
			Totals totals,
			boolean hasOpenEntry,
			int shifts,
			Instant submittedAt,
			Flags flags,
			boolean autoDecided,
			List<String> issues,
			int pendingFixes
	) {
		public TeamPeriodRow(UUID userId, String name, String role, String roleName, String status, Totals totals,
				boolean hasOpenEntry, int shifts, Instant submittedAt, Flags flags) {
			this(userId, name, role, roleName, status, totals, hasOpenEntry, shifts, submittedAt, flags, false, List.of(), 0);
		}
	}

	/** Things a manager should look at before approving. */
	public record Flags(int late, int leftEarly, int noShow, int autoClosed, int mealWaived, int breakOver, int edited) {
		public static final Flags NONE = new Flags(0, 0, 0, 0, 0, 0, 0);

		public int total() {
			return late + leftEarly + noShow + autoClosed + mealWaived + breakOver;
		}
	}

	public record TeamPeriodView(
			LocalDate periodStart,
			LocalDate periodEnd,
			LocalDate previousStart,
			LocalDate nextStart,
			List<TeamPeriodRow> rows,
			com.crm.crm_backend.timeclock.api.dto.PayrollDtos.PeriodView closed,
			List<com.crm.crm_backend.timeclock.api.dto.PayrollDtos.FixView> fixes
	) {
		public TeamPeriodView(LocalDate periodStart, LocalDate periodEnd, LocalDate previousStart, LocalDate nextStart,
				List<TeamPeriodRow> rows) {
			this(periodStart, periodEnd, previousStart, nextStart, rows, null, List.of());
		}
	}

	/* ── Who's working ──────────────────────────────────────────────── */

	public record NowRow(
			UUID userId,
			String name,
			String role,
			String roleName,
			String state,               // OUT | IN | BREAK
			Instant since,
			long todayMinutes,
			long weekMinutes,
			boolean longShift,
			String timeOffToday,
			Instant scheduledStart,
			Instant scheduledEnd,
			long lateMinutes,           // late for today's shift (punched late, or not in yet)
			boolean notIn,              // scheduled shift started and not clocked in
			String breakType
	) {
	}

	/* ── Time off ───────────────────────────────────────────────────── */

	public record PtoBody(String type, LocalDate startDate, LocalDate endDate, BigDecimal hours, String reason) {
	}

	public record PtoDecision(String note) {
	}

	public record PtoView(
			UUID id,
			UUID userId,
			String userName,
			String type,
			LocalDate startDate,
			LocalDate endDate,
			BigDecimal hours,
			String reason,
			String status,
			String decidedByName,
			Instant decidedAt,
			String decisionNote,
			Instant createdAt,
			boolean canCancel,
			boolean canDecide,
			String bank,                // PTO | SICK | null (not from a balance)
			BigDecimal available,       // hours left in that bank; null if not tracked
			String ruleNote             // why a pending request wasn't approved automatically (busy days), or null
	) {
	}

	/* ── Balances ───────────────────────────────────────────────────── */

	/**
	 * One balance. {@code method}/{@code rate}: how it is earned under the person's policy (rate already
	 * includes any years-of-service step). {@code accrualPerHours} is set only for "per hour worked".
	 */
	public record BankView(String bank, String label, BigDecimal earned, BigDecimal used, BigDecimal pending, BigDecimal available,
			BigDecimal accrualPerHours, BigDecimal capHours, String method, BigDecimal rate, BigDecimal carryover, LocalDate usableFrom) {
	}

	public record LedgerView(UUID id, String bank, String kind, BigDecimal hours, String note, String createdByName, Instant createdAt) {
	}

	public record BalanceView(UUID userId, String userName, boolean tracked, List<BankView> banks, List<LedgerView> history,
			String policyName, String policySource, LocalDate hireDate) {
	}

	public record TeamBalanceRow(UUID userId, String name, String roleName, BankView pto, BankView sick, UUID policyId, String policyName,
			String policySource, LocalDate hireDate, String employmentType) {
	}

	public record AdjustRequest(UUID userId, String bank, BigDecimal hours, String note) {
	}

	/* ── Pay rates ──────────────────────────────────────────────────── */

	public record RateView(UUID id, UUID userId, LocalDate effectiveFrom, BigDecimal hourlyRate, boolean otExempt, Instant createdAt) {
	}

	public record PersonRates(UUID userId, String name, String roleName, RateView current, List<RateView> history) {
	}

	public record RateRequest(UUID userId, LocalDate effectiveFrom, BigDecimal hourlyRate, Boolean otExempt) {
	}

	/* ── Schedule ───────────────────────────────────────────────────── */

	/**
	 * A scheduled shift. {@code status} is DRAFT (managers only) or PUBLISHED; {@code problems} are the checks it fails
	 * (overlap, time off, availability, rest, overtime, licenses), shown to managers; {@code offerId} is set while its
	 * owner is offering it to someone else.
	 */
	public record ShiftView(UUID id, UUID userId, String userName, LocalDate date, Instant startsAt, Instant endsAt, long minutes,
			String note, String status, UUID patternId, List<String> problems, UUID offerId) {
		public ShiftView(UUID id, UUID userId, String userName, LocalDate date, Instant startsAt, Instant endsAt, long minutes, String note) {
			this(id, userId, userName, date, startsAt, endsAt, minutes, note, "PUBLISHED", null, List.of(), null);
		}
	}

	/** {@code draft} true = only managers see it until the week is published. */
	public record ShiftRequest(UUID userId, Instant startsAt, Instant endsAt, String note, Boolean draft) {
		public ShiftRequest(UUID userId, Instant startsAt, Instant endsAt, String note) {
			this(userId, startsAt, endsAt, note, null);
		}
	}

	public record CopyWeekRequest(LocalDate fromWeekStart, LocalDate toWeekStart) {
	}

	/**
	 * The schedule for a range. Managers also get drafts, coverage per day, weekly scheduled hours per person and
	 * everyone's availability; staff get their own published shifts plus open shifts and offers they can take.
	 */
	public record ScheduleView(LocalDate from, LocalDate to, String timezone, boolean canEdit, List<Member> people, List<ShiftView> shifts,
			List<ScheduleDtos.OpenShiftView> openShifts, List<ScheduleDtos.TradeView> trades, List<ScheduleDtos.CoverageDay> coverage,
			Map<UUID, Long> weekMinutes, Integer weeklyOtMinutes, List<ScheduleDtos.AvailabilityView> availability, int drafts) {
		public ScheduleView(LocalDate from, LocalDate to, String timezone, boolean canEdit, List<Member> people, List<ShiftView> shifts) {
			this(from, to, timezone, canEdit, people, shifts, List.of(), List.of(), List.of(), Map.of(), null, List.of(), 0);
		}
	}

	/* ── Alerts ─────────────────────────────────────────────────────── */

	public record AlertView(UUID id, String kind, String title, String body, String link, boolean read, Instant createdAt) {
	}

	public record AlertsView(long unread, List<AlertView> items) {
	}

	/* ── Payroll ────────────────────────────────────────────────────── */

	public record PayrollRow(
			UUID userId,
			String name,
			String email,
			String role,
			String roleName,
			long regularMinutes,
			long overtimeMinutes,
			long ptoMinutes,
			long breakMinutes,
			long paidMinutes,
			int shifts,
			boolean hasOpenEntry,
			String timesheetStatus,
			long paidBreakMinutes,
			BigDecimal hourlyRate,      // rate on the last day of the range; null = no rate set
			boolean otExempt,
			BigDecimal regularPay,
			BigDecimal overtimePay,
			BigDecimal ptoPay,
			BigDecimal grossPay,        // null when no rate is set
			boolean missingRate,
			Flags flags,
			long holidayWorkedMinutes,  // minutes worked on company holidays
			BigDecimal holidayPay,      // extra pay for working on a holiday (policy rate above 1x); null without a rate
			long doubleTimeMinutes,
			BigDecimal doubleTimePay,
			String payrollId            // employee ID at the payroll provider
	) {
	}

	public record PayrollView(LocalDate from, LocalDate to, boolean payPeriod, List<PayrollRow> rows, Totals totals,
			BigDecimal grossPay, BigDecimal otMultiplier, int unapproved, int missingRates, BigDecimal dtMultiplier,
			com.crm.crm_backend.timeclock.api.dto.PayrollDtos.PeriodView closed, String format) {
	}

	/* ── Settings ───────────────────────────────────────────────────── */

	public record SettingsView(
			String timezone,
			String payPeriod,
			LocalDate periodAnchor,
			String weekStart,
			BigDecimal dailyOtHours,
			BigDecimal weeklyOtHours,
			int roundingMinutes,
			boolean allowManualEntries,
			boolean canEdit,
			boolean manager,
			LocalDate currentPeriodStart,
			LocalDate currentPeriodEnd,
			int restBreakMinutes,
			boolean restBreakPaid,
			int mealBreakMinutes,
			BigDecimal mealBreakAfterHours,
			BigDecimal autoClockOutHours,
			BigDecimal otMultiplier,
			int lateGraceMinutes,
			Integer earlyClockInMinutes,
			boolean trackBalances,
			BigDecimal ptoAccrualPerHours,
			BigDecimal ptoCapHours,
			BigDecimal sickAccrualPerHours,
			BigDecimal sickCapHours,
			boolean emailAlerts,
			boolean ownerTracksTime,
			/** The signed-in person clocks in (false for an owner when owners don't track time). */
			boolean tracksTime
	) {
	}

	public record SettingsRequest(
			String timezone,
			String payPeriod,
			LocalDate periodAnchor,
			String weekStart,
			BigDecimal dailyOtHours,
			BigDecimal weeklyOtHours,
			Integer roundingMinutes,
			Boolean allowManualEntries,
			Integer restBreakMinutes,
			Boolean restBreakPaid,
			Integer mealBreakMinutes,
			BigDecimal mealBreakAfterHours,
			BigDecimal autoClockOutHours,
			BigDecimal otMultiplier,
			Integer lateGraceMinutes,
			Integer earlyClockInMinutes,
			Boolean trackBalances,
			BigDecimal ptoAccrualPerHours,
			BigDecimal ptoCapHours,
			BigDecimal sickAccrualPerHours,
			BigDecimal sickCapHours,
			Boolean emailAlerts,
			Boolean ownerTracksTime
	) {
	}
}
