package com.crm.crm_backend.timeclock.api.dto;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

/** Phase 2 scheduling: patterns, availability, open shifts, trades, coverage and rules. */
public final class ScheduleDtos {

	private ScheduleDtos() {
	}

	/* ── Repeating patterns ─────────────────────────────────────────── */

	public record PatternView(UUID id, UUID userId, String userName, List<Integer> weekdays, LocalTime startTime, LocalTime endTime,
			int everyWeeks, LocalDate startsOn, LocalDate endsOn, String note, LocalDate generatedUntil, long minutes) {
	}

	public record PatternRequest(UUID userId, List<Integer> weekdays, LocalTime startTime, LocalTime endTime, Integer everyWeeks,
			LocalDate startsOn, LocalDate endsOn, String note) {
	}

	public record PatternsView(List<PatternView> patterns, int weeksAhead, boolean publishRightAway) {
	}

	/* ── Availability ───────────────────────────────────────────────── */

	public record AvailabilityView(UUID id, UUID userId, String userName, int weekday, LocalTime startTime, LocalTime endTime, String note) {
	}

	public record AvailabilityRequest(UUID userId, Integer weekday, LocalTime startTime, LocalTime endTime, String note) {
	}

	/* ── Open shifts ────────────────────────────────────────────────── */

	/**
	 * An open shift. {@code myProblems} (staff) says why the viewer can't simply pick it up; {@code requestedByMe} is set
	 * when they already asked for it; {@code requests} counts pick-up requests waiting for a manager.
	 */
	public record OpenShiftView(UUID id, LocalDate date, Instant startsAt, Instant endsAt, long minutes, String note, List<String> roleKeys,
			List<String> roleNames, String status, String source, String releasedByName, String filledByName, int requests,
			List<String> myProblems, boolean requestedByMe) {
	}

	public record OpenShiftRequest(Instant startsAt, Instant endsAt, String note, List<String> roleKeys) {
	}

	public record AssignRequest(UUID userId) {
	}

	/** Someone who could work an open shift, best first: no problems, then fewest hours that week. */
	public record Candidate(UUID userId, String name, String roleName, long weekMinutes, List<String> problems) {
	}

	public record CandidatesView(UUID openShiftId, List<Candidate> candidates) {
	}

	public record AutoFillRequest(LocalDate from, LocalDate to) {
	}

	public record AutoFillResult(int filled, int left, List<String> notes) {
	}

	/* ── Trades (pick-ups and give-aways) ───────────────────────────── */

	public record TradeView(UUID id, String kind, String status, UUID shiftId, UUID openShiftId, LocalDate date, Instant startsAt,
			Instant endsAt, UUID fromUserId, String fromName, UUID toUserId, String toName, List<String> problems, String note,
			String decidedByName, Instant decidedAt, Instant createdAt, boolean canTake, boolean canDecide, boolean canCancel) {
	}

	public record GiveAwayRequest(UUID toUserId, String note) {
	}

	public record DecideTradeRequest(String note) {
	}

	/* ── Coverage ───────────────────────────────────────────────────── */

	/**
	 * Staffing for one day: appointments booked, people on shift, people needed by the practice's rule, and people who
	 * have appointments assigned but no shift.
	 */
	public record CoverageDay(LocalDate date, int appointments, int staff, Integer needed, List<String> unscheduled) {
	}

	/* ── Rules ──────────────────────────────────────────────────────── */

	public record ScheduleRulesView(int weeksAhead, boolean publishPatternShifts, boolean autoApproveTrades, boolean openShiftOnTimeOff,
			Integer minRestHours, Integer appointmentsPerStaff, boolean canEdit) {
	}

	public record ScheduleRulesRequest(Integer weeksAhead, Boolean publishPatternShifts, Boolean autoApproveTrades,
			Boolean openShiftOnTimeOff, Integer minRestHours, Integer appointmentsPerStaff) {
	}

	public record PublishRequest(LocalDate from, LocalDate to) {
	}

	public record PublishResult(int published, int people) {
	}
}
