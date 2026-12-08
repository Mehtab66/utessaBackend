package com.crm.crm_backend.timeclock.api.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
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
			long scheduledMinutes
	) {
		public static final Totals ZERO = new Totals(0, 0, 0, 0, 0, 0, 0, 0);

		public Totals plus(Totals o) {
			return new Totals(workedMinutes + o.workedMinutes, regularMinutes + o.regularMinutes,
					overtimeMinutes + o.overtimeMinutes, breakMinutes + o.breakMinutes,
					ptoMinutes + o.ptoMinutes, paidMinutes + o.paidMinutes, paidBreakMinutes + o.paidBreakMinutes,
					scheduledMinutes + o.scheduledMinutes);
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
			boolean noShow
	) {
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
			Flags flags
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
			Flags flags
	) {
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
			List<TeamPeriodRow> rows
	) {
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
			BigDecimal available        // hours left in that bank; null if not tracked
	) {
	}

	/* ── Balances ───────────────────────────────────────────────────── */

	public record BankView(String bank, String label, BigDecimal earned, BigDecimal used, BigDecimal pending, BigDecimal available,
			BigDecimal accrualPerHours, BigDecimal capHours) {
	}

	public record LedgerView(UUID id, String bank, String kind, BigDecimal hours, String note, String createdByName, Instant createdAt) {
	}

	public record BalanceView(UUID userId, String userName, boolean tracked, List<BankView> banks, List<LedgerView> history) {
	}

	public record TeamBalanceRow(UUID userId, String name, String roleName, BankView pto, BankView sick) {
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

	public record ShiftView(UUID id, UUID userId, String userName, LocalDate date, Instant startsAt, Instant endsAt, long minutes,
			String note) {
	}

	public record ShiftRequest(UUID userId, Instant startsAt, Instant endsAt, String note) {
	}

	public record CopyWeekRequest(LocalDate fromWeekStart, LocalDate toWeekStart) {
	}

	public record ScheduleView(LocalDate from, LocalDate to, String timezone, boolean canEdit, List<Member> people, List<ShiftView> shifts) {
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
			Flags flags
	) {
	}

	public record PayrollView(LocalDate from, LocalDate to, boolean payPeriod, List<PayrollRow> rows, Totals totals,
			BigDecimal grossPay, BigDecimal otMultiplier, int unapproved, int missingRates) {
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
			boolean emailAlerts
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
			Boolean emailAlerts
	) {
	}
}
