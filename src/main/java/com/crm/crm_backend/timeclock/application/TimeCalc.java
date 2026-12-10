package com.crm.crm_backend.timeclock.application;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.crm.crm_backend.timeclock.domain.TimeEntry;

/**
 * Pure time arithmetic for the Time Clock: worked minutes, rounding, pay periods and overtime.
 *
 * <p>Rules: a shift counts on the day it started (in the practice's time zone). Rounding applies to
 * finished shifts only. Overtime: hours over the daily limit are overtime first; then, within each
 * workweek, regular hours past the weekly limit are overtime (the later hours of the week). With a
 * daily double-time limit, hours past it are double time (not overtime).
 */
public final class TimeCalc {

	private TimeCalc() {
	}

	/**
	 * The practice's rules. {@code restMinutes}/{@code restPaid}: a rest break is paid up to its planned
	 * length when {@code restPaid}; time past that (and every meal break) is unpaid.
	 */
	public record Rules(ZoneId zone, DayOfWeek weekStart, Integer dailyOtMinutes, Integer weeklyOtMinutes, int roundingMinutes,
			int restMinutes, boolean restPaid, Integer dailyDtMinutes) {

		public Rules(ZoneId zone, DayOfWeek weekStart, Integer dailyOtMinutes, Integer weeklyOtMinutes, int roundingMinutes,
				int restMinutes, boolean restPaid) {
			this(zone, weekStart, dailyOtMinutes, weeklyOtMinutes, roundingMinutes, restMinutes, restPaid, null);
		}

		public Rules(ZoneId zone, DayOfWeek weekStart, Integer dailyOtMinutes, Integer weeklyOtMinutes, int roundingMinutes) {
			this(zone, weekStart, dailyOtMinutes, weeklyOtMinutes, roundingMinutes, 10, true, null);
		}

		/** Same rules with no overtime or double time (salaried / overtime-exempt people). */
		public Rules withoutOvertime() {
			return new Rules(zone, weekStart, null, null, roundingMinutes, restMinutes, restPaid, null);
		}
	}

	/**
	 * breakMinutes = unpaid breaks (taken off pay); paidBreakMinutes = paid rest breaks (inside worked time).
	 * worked = regular + overtime + doubleTime.
	 */
	public record DayTotals(LocalDate date, long workedMinutes, long regularMinutes, long overtimeMinutes, long breakMinutes,
			long paidBreakMinutes, long doubleTimeMinutes) {

		public DayTotals(LocalDate date, long workedMinutes, long regularMinutes, long overtimeMinutes, long breakMinutes,
				long paidBreakMinutes) {
			this(date, workedMinutes, regularMinutes, overtimeMinutes, breakMinutes, paidBreakMinutes, 0);
		}

		public DayTotals(LocalDate date, long workedMinutes, long regularMinutes, long overtimeMinutes, long breakMinutes) {
			this(date, workedMinutes, regularMinutes, overtimeMinutes, breakMinutes, 0, 0);
		}
	}

	public record Period(LocalDate start, LocalDate end) {
	}

	/* ── Shifts ─────────────────────────────────────────────────────── */

	/** Rounds to the nearest {@code minutes}; 0 or 1 = no rounding (exact time). */
	public static Instant round(Instant t, int minutes) {
		if (minutes <= 1) {
			return t;
		}
		Instant m = t.truncatedTo(ChronoUnit.MINUTES);
		if (t.getEpochSecond() % 60 >= 30) {
			m = m.plus(1, ChronoUnit.MINUTES);
		}
		long epochMin = m.getEpochSecond() / 60;
		long rem = Math.floorMod(epochMin, minutes);
		long rounded = rem * 2 >= minutes ? epochMin - rem + minutes : epochMin - rem;
		return Instant.ofEpochSecond(rounded * 60);
	}

	/** Paid minutes of one shift: (out − in) − unpaid breaks. An open shift counts up to {@code now}, unrounded. */
	public static long workedMinutes(TimeEntry e, Instant now, int rounding) {
		return workedMinutes(e, now, rounding, 10, true);
	}

	public static long workedMinutes(TimeEntry e, Instant now, Rules r) {
		return workedMinutes(e, now, r.roundingMinutes(), r.restMinutes(), r.restPaid());
	}

	private static long workedMinutes(TimeEntry e, Instant now, int rounding, int restMinutes, boolean restPaid) {
		Instant in;
		Instant out;
		long breaks;
		if (e.isOpen()) {
			in = e.getClockIn();
			out = now;
			breaks = e.unpaidBreakMinutesAt(now, restMinutes, restPaid);
		} else {
			in = round(e.getClockIn(), rounding);
			out = round(e.getClockOut(), rounding);
			breaks = e.getBreakMinutes();
		}
		long gross = Math.max(0, Duration.between(in, out).toMinutes());
		return Math.max(0, gross - breaks);
	}

	/** Unpaid break minutes of a shift (a running break included). */
	public static long breakMinutes(TimeEntry e, Instant now, Rules r) {
		return e.isOpen() ? e.unpaidBreakMinutesAt(now, r.restMinutes(), r.restPaid()) : e.getBreakMinutes();
	}

	/** Paid rest break minutes of a shift (a running paid rest break included). */
	public static long paidBreakMinutes(TimeEntry e, Instant now, Rules r) {
		return e.isOpen() ? e.paidBreakMinutesAt(now, r.restMinutes(), r.restPaid()) : e.getPaidBreakMinutes();
	}

	public static LocalDate workDate(TimeEntry e, ZoneId zone) {
		return e.getClockIn().atZone(zone).toLocalDate();
	}

	/* ── Weeks and pay periods ──────────────────────────────────────── */

	public static LocalDate startOfWeek(LocalDate d, DayOfWeek weekStart) {
		return d.with(TemporalAdjusters.previousOrSame(weekStart));
	}

	public static Period periodFor(LocalDate d, String payPeriod, LocalDate anchor) {
		switch (payPeriod == null ? "BIWEEKLY" : payPeriod) {
			case "SEMI_MONTHLY" -> {
				return d.getDayOfMonth() <= 15
						? new Period(d.withDayOfMonth(1), d.withDayOfMonth(15))
						: new Period(d.withDayOfMonth(16), d.withDayOfMonth(d.lengthOfMonth()));
			}
			case "WEEKLY" -> {
				return fixed(d, anchor, 7);
			}
			default -> {
				return fixed(d, anchor, 14);
			}
		}
	}

	private static Period fixed(LocalDate d, LocalDate anchor, int length) {
		long diff = ChronoUnit.DAYS.between(anchor, d);
		long index = Math.floorDiv(diff, length);
		LocalDate start = anchor.plusDays(index * length);
		return new Period(start, start.plusDays(length - 1));
	}

	/* ── Daily totals with overtime ─────────────────────────────────── */

	/**
	 * Totals for every day in [from, to] for ONE person. {@code entries} must include every shift of
	 * the workweeks that overlap the range, so weekly overtime is counted correctly.
	 */
	public static Map<LocalDate, DayTotals> days(List<TimeEntry> entries, Rules r, LocalDate from, LocalDate to, Instant now) {
		LocalDate weekFrom = startOfWeek(from, r.weekStart());
		LocalDate weekTo = startOfWeek(to, r.weekStart()).plusDays(6);

		Map<LocalDate, Long> worked = new HashMap<>();
		Map<LocalDate, Long> breaks = new HashMap<>();
		Map<LocalDate, Long> paidBreaks = new HashMap<>();
		for (TimeEntry e : entries) {
			LocalDate day = workDate(e, r.zone());
			if (day.isBefore(weekFrom) || day.isAfter(weekTo)) {
				continue;
			}
			worked.merge(day, workedMinutes(e, now, r), Long::sum);
			breaks.merge(day, breakMinutes(e, now, r), Long::sum);
			paidBreaks.merge(day, paidBreakMinutes(e, now, r), Long::sum);
		}

		Map<LocalDate, DayTotals> out = new LinkedHashMap<>();
		for (LocalDate week = weekFrom; !week.isAfter(weekTo); week = week.plusWeeks(1)) {
			long weekRegular = 0;
			for (int i = 0; i < 7; i++) {
				LocalDate day = week.plusDays(i);
				long w = worked.getOrDefault(day, 0L);
				long dt = r.dailyDtMinutes() == null ? 0 : Math.max(0, w - r.dailyDtMinutes());
				long belowDt = w - dt;
				long dailyOt = r.dailyOtMinutes() == null ? 0 : Math.max(0, belowDt - r.dailyOtMinutes());
				long regular = belowDt - dailyOt;
				long weeklyOt = 0;
				if (r.weeklyOtMinutes() != null) {
					long room = Math.max(0, r.weeklyOtMinutes() - weekRegular);
					if (regular > room) {
						weeklyOt = regular - room;
						regular = room;
					}
				}
				weekRegular += regular;
				if (!day.isBefore(from) && !day.isAfter(to)) {
					out.put(day, new DayTotals(day, w, regular, dailyOt + weeklyOt, breaks.getOrDefault(day, 0L),
							paidBreaks.getOrDefault(day, 0L), dt));
				}
			}
		}
		return out;
	}
}
