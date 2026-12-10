package com.crm.crm_backend.timeclock.api.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Phase 3: fix requests, closed pay periods, payroll rules and IDs. */
public final class PayrollDtos {

	private PayrollDtos() {
	}

	/* ── Fix requests ───────────────────────────────────────────────── */

	public record FixRequest(UUID entryId, Instant clockIn, Instant clockOut, Integer breakMinutes, String reason) {
	}

	public record FixDecision(String note) {
	}

	public record FixView(
			UUID id,
			UUID userId,
			String userName,
			UUID entryId,               // null = a missing shift to add
			LocalDate date,
			Instant oldClockIn,
			Instant oldClockOut,
			Instant clockIn,
			Instant clockOut,
			int breakMinutes,
			String reason,
			String status,              // PENDING | APPROVED | DENIED | CANCELLED
			String decidedByName,
			Instant decidedAt,
			String decisionNote,
			Instant createdAt,
			boolean canDecide,
			boolean canCancel
	) {
	}

	/* ── Pay periods ────────────────────────────────────────────────── */

	public record PeriodView(
			UUID id,
			LocalDate periodStart,
			LocalDate periodEnd,
			Instant closedAt,
			String closedByName,
			boolean autoClosed,
			int people,
			long regularMinutes,
			long overtimeMinutes,
			long doubleMinutes,
			long ptoMinutes,
			BigDecimal grossPay,
			Instant exportedAt
	) {
	}

	public record PeriodRequest(LocalDate periodStart) {
	}

	/* ── Rules ──────────────────────────────────────────────────────── */

	public record PayrollRulesView(
			boolean autoSubmitTimesheets,
			boolean autoApproveTimesheets,
			int timesheetGraceHours,
			boolean autoApplyFixes,
			BigDecimal dailyOtHours,
			BigDecimal weeklyOtHours,
			BigDecimal otMultiplier,
			BigDecimal dailyDtHours,
			BigDecimal dtMultiplier,
			BigDecimal otWarningHours,
			boolean weeklySummary,
			boolean autoClosePeriods,
			String payrollFormat,
			List<PeriodView> recentPeriods
	) {
	}

	public record PayrollRulesRequest(
			Boolean autoSubmitTimesheets,
			Boolean autoApproveTimesheets,
			Integer timesheetGraceHours,
			Boolean autoApplyFixes,
			BigDecimal dailyDtHours,
			BigDecimal dtMultiplier,
			BigDecimal otWarningHours,
			Boolean weeklySummary,
			Boolean autoClosePeriods,
			String payrollFormat
	) {
	}

	public record PayrollIdRequest(String payrollId) {
	}

	/** What the automatic run did for one pay period (for tests and the manager's alert). */
	public record AutoRunResult(int submitted, int approved, int needLook, boolean closed) {
	}
}
