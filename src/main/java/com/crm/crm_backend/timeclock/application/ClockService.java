package com.crm.crm_backend.timeclock.application;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.EntryView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.Member;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.NowRow;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.ShiftView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.StatusView;
import com.crm.crm_backend.timeclock.domain.ScheduleShift;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.domain.TimeEntry;
import com.crm.crm_backend.timeclock.domain.Timesheet;
import com.crm.crm_backend.timeclock.infrastructure.TimeEntryRepository;

/** Punching: clock in, rest and meal breaks, clock out, your own status and the live "who's working" board. */
@Service
public class ClockService {

	/** A shift still open after this long is flagged as a probable missed clock-out. */
	static final Duration LONG_SHIFT = Duration.ofHours(12);

	public static final String MEAL_TAKEN = "TAKEN";
	public static final String MEAL_WAIVED = "WAIVED";

	private final TimeEntryRepository entries;
	private final TcSupport support;
	private final EntryAuditor audit;
	private final ScheduleService schedule;
	private final AlertService alerts;

	public ClockService(TimeEntryRepository entries, TcSupport support, EntryAuditor audit, ScheduleService schedule, AlertService alerts) {
		this.entries = entries;
		this.support = support;
		this.audit = audit;
		this.schedule = schedule;
		this.alerts = alerts;
	}

	/* ── Punches ────────────────────────────────────────────────────── */

	@Transactional
	public StatusView clockIn(UserPrincipal p, String note) {
		support.requireTracksTime(p);
		UUID org = support.org(p);
		TcSettings s = support.settings(org);
		ZoneId zone = TcSupport.zone(s);
		if (entries.findFirstByOrganizationIdAndUserIdAndClockOutIsNull(org, p.userId()).isPresent()) {
			throw ApiException.conflict("You're already clocked in.");
		}
		Instant now = now();
		LocalDate today = now.atZone(zone).toLocalDate();
		String status = support.statusOn(org, p.userId(), today);
		if (!Timesheet.OPEN.equals(status) && !Timesheet.REJECTED.equals(status)) {
			throw ApiException.conflict("This pay period's timesheet is already " + status.toLowerCase()
					+ ". Ask a manager to reopen it before clocking in.");
		}
		Instant earliest = earliestClockIn(s, schedule.between(org, p.userId(), today, today, zone), now);
		if (earliest != null) {
			throw ApiException.conflict("Your shift starts at " + TimeText.time(earliest.plus(s.getEarlyClockInMinutes(), ChronoUnit.MINUTES), zone)
					+ ". You can clock in from " + TimeText.time(earliest, zone) + ".");
		}
		TimeEntry e = new TimeEntry();
		e.setOrganizationId(org);
		e.setUserId(p.userId());
		e.setClockIn(now);
		e.setNote(TcSupport.clean(note, 500));
		e.setSource(TimeEntry.WEB);
		e.setCreatedBy(p.userId());
		e.setUpdatedBy(p.userId());
		try {
			entries.saveAndFlush(e);
		} catch (DataIntegrityViolationException ex) {
			throw ApiException.conflict("You're already clocked in.");
		}
		audit.record(p, e, "CREATED", "Clocked in", null);
		return status(p);
	}

	/**
	 * When the practice limits early clock-in and the person has a shift later today (and none running now):
	 * the earliest time they may clock in, if that is still in the future. Otherwise null.
	 */
	public static Instant earliestClockIn(TcSettings s, List<ScheduleShift> today, Instant now) {
		if (s.getEarlyClockInMinutes() == null || today.isEmpty()) {
			return null;
		}
		boolean running = today.stream().anyMatch(sh -> !sh.getStartsAt().isAfter(now) && sh.getEndsAt().isAfter(now));
		if (running) {
			return null;
		}
		return today.stream()
				.filter(sh -> sh.getStartsAt().isAfter(now))
				.map(sh -> sh.getStartsAt().minus(s.getEarlyClockInMinutes(), ChronoUnit.MINUTES))
				.min(Instant::compareTo)
				.filter(earliest -> now.isBefore(earliest))
				.orElse(null);
	}

	@Transactional
	public StatusView startBreak(UserPrincipal p, String type) {
		support.require(p);
		TimeEntry e = open(p);
		if (e.getBreakStartedAt() != null) {
			throw ApiException.conflict("You're already on a break.");
		}
		String t = type == null ? TimeEntry.REST : type.trim().toUpperCase();
		if (!TimeEntry.REST.equals(t) && !TimeEntry.MEAL.equals(t)) {
			throw ApiException.badRequest("Choose a rest break or a meal break.");
		}
		e.setBreakStartedAt(now());
		e.setBreakType(t);
		e.setUpdatedBy(p.userId());
		entries.save(e);
		return status(p);
	}

	@Transactional
	public StatusView endBreak(UserPrincipal p) {
		support.require(p);
		TimeEntry e = open(p);
		if (e.getBreakStartedAt() == null) {
			throw ApiException.conflict("You're not on a break.");
		}
		finishBreak(e, now(), support.settings(support.org(p)));
		e.setUpdatedBy(p.userId());
		entries.save(e);
		return status(p);
	}

	@Transactional
	public StatusView clockOut(UserPrincipal p, String note, String mealBreak) {
		support.require(p);
		UUID org = support.org(p);
		TcSettings s = support.settings(org);
		TimeEntry e = open(p);
		Instant now = now();
		if (!now.isAfter(e.getClockIn())) {
			now = e.getClockIn().plusSeconds(1);
		}
		if (e.getBreakStartedAt() != null) {
			finishBreak(e, now, s);
		}
		String meal = mealBreak == null ? null : mealBreak.trim().toUpperCase();
		if (needsMealCheck(e, s, now)) {
			if (meal == null) {
				throw ApiException.conflict("This shift is over " + hoursText(s.getMealBreakAfterHours())
						+ " hours with no meal break. Tell us whether you took one before clocking out.");
			}
			if (MEAL_TAKEN.equals(meal)) {
				long gross = Duration.between(e.getClockIn(), now).toMinutes();
				int add = (int) Math.min(s.getMealBreakMinutes(), Math.max(0, gross - e.getBreakMinutes() - e.getPaidBreakMinutes() - 1));
				e.setBreakMinutes(e.getBreakMinutes() + add);
				e.setMealTaken(true);
				e.setNote(appendNote(e.getNote(), "Meal break (" + add + " min) added at clock-out"));
			} else if (MEAL_WAIVED.equals(meal)) {
				e.setMealWaived(true);
				alerts.notifyManagers(org, p.userId(), new AlertService.Alert("MEAL_WAIVED",
						support.name(p.userId()) + " worked through their meal break",
						"Shift of " + TimeText.span(e.getClockIn(), now, TcSupport.zone(s)) + ". Check your state's meal break rules.",
						"/app/timeclock/approvals"));
			} else {
				throw ApiException.badRequest("Answer the meal break question with TAKEN or WAIVED.");
			}
		}
		e.setClockOut(now);
		e.setNote(appendNote(e.getNote(), TcSupport.clean(note, 500)));
		e.setUpdatedBy(p.userId());
		entries.save(e);
		audit.record(p, e, "UPDATED", "Clocked out", null);
		return status(p);
	}

	/** A long-enough shift with no meal break taken or waived. */
	public static boolean needsMealCheck(TimeEntry e, TcSettings s, Instant at) {
		if (s.getMealBreakAfterHours() == null || e.isMealTaken() || e.isMealWaived()) {
			return false;
		}
		if (e.getBreakStartedAt() != null && TimeEntry.MEAL.equals(e.getBreakType())) {
			return false;
		}
		long gross = Duration.between(e.getClockIn(), at).toMinutes();
		return gross > s.getMealBreakAfterHours().multiply(BigDecimal.valueOf(60)).longValue();
	}

	private static String hoursText(BigDecimal h) {
		return h.stripTrailingZeros().toPlainString();
	}

	static String appendNote(String note, String extra) {
		if (extra == null) {
			return note;
		}
		return note == null ? extra : TcSupport.clean(note + " · " + extra, 1000);
	}

	private TimeEntry open(UserPrincipal p) {
		return entries.findFirstByOrganizationIdAndUserIdAndClockOutIsNull(support.org(p), p.userId())
				.orElseThrow(() -> ApiException.conflict("You're not clocked in."));
	}

	/**
	 * Ends the running break. A rest break is paid up to its planned length when the practice pays rest
	 * breaks; time past that is unpaid and flagged. A meal break is unpaid.
	 */
	public static void finishBreak(TimeEntry e, Instant at, TcSettings s) {
		long mins = Math.max(0, Math.round(Duration.between(e.getBreakStartedAt(), at).getSeconds() / 60.0));
		String type = e.getBreakType() == null ? TimeEntry.MEAL : e.getBreakType();
		if (TimeEntry.REST.equals(type)) {
			long over = Math.max(0, mins - s.getRestBreakMinutes());
			if (s.isRestBreakPaid()) {
				e.setPaidBreakMinutes((int) (e.getPaidBreakMinutes() + (mins - over)));
				e.setBreakMinutes((int) (e.getBreakMinutes() + over));
			} else {
				e.setBreakMinutes((int) (e.getBreakMinutes() + mins));
			}
			e.setBreakOverMinutes((int) (e.getBreakOverMinutes() + over));
		} else {
			e.setBreakMinutes((int) (e.getBreakMinutes() + mins));
			e.setMealTaken(true);
		}
		e.setBreakStartedAt(null);
		e.setBreakType(null);
	}

	private static Instant now() {
		return Instant.now().truncatedTo(ChronoUnit.SECONDS);
	}

	/* ── My status ──────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public StatusView status(UserPrincipal p) {
		support.require(p);
		UUID org = support.org(p);
		TcSettings s = support.settings(org);
		ZoneId zone = TcSupport.zone(s);
		Instant now = Instant.now();
		LocalDate today = now.atZone(zone).toLocalDate();
		TimeCalc.Rules rules = TcSupport.rulesFor(s, p.userId(), support.exemptOn(org, today));
		TimeCalc.Period period = TcSupport.period(s, today);
		LocalDate weekStart = TimeCalc.startOfWeek(today, rules.weekStart());

		LocalDate from = period.start().isBefore(weekStart) ? period.start() : weekStart;
		LocalDate weekFrom = TimeCalc.startOfWeek(from, rules.weekStart());
		LocalDate to = period.end().isAfter(weekStart.plusDays(6)) ? period.end() : weekStart.plusDays(6);
		List<TimeEntry> mine = entries.findByOrganizationIdAndUserIdAndClockInGreaterThanEqualAndClockInLessThanOrderByClockInAsc(
				org, p.userId(), TcSupport.startOf(weekFrom, zone), TcSupport.startOf(TimeCalc.startOfWeek(to, rules.weekStart()).plusDays(7), zone));
		TimeEntry open = entries.findFirstByOrganizationIdAndUserIdAndClockOutIsNull(org, p.userId()).orElse(null);
		if (open != null && mine.stream().noneMatch(e -> e.getId().equals(open.getId()))) {
			mine = new ArrayList<>(mine);
			mine.add(open);
		}

		Map<LocalDate, TimeCalc.DayTotals> days = TimeCalc.days(mine, rules, from, to, now);
		long todayMin = days.getOrDefault(today, empty(today)).workedMinutes();
		long weekMin = 0;
		long weekOt = 0;
		for (int i = 0; i < 7; i++) {
			TimeCalc.DayTotals d = days.getOrDefault(weekStart.plusDays(i), empty(today));
			weekMin += d.workedMinutes();
			weekOt += d.overtimeMinutes() + d.doubleTimeMinutes();
		}
		long periodMin = days.values().stream()
				.filter(d -> !d.date().isBefore(period.start()) && !d.date().isAfter(period.end()))
				.mapToLong(TimeCalc.DayTotals::workedMinutes).sum();

		String name = support.name(p.userId());
		String tsStatus = support.statusOn(org, p.userId(), today);
		List<ScheduleShift> plan = schedule.between(org, p.userId(), today.minusDays(1), today.plusDays(7), zone);
		List<EntryView> todays = mine.stream()
				.filter(e -> TimeCalc.workDate(e, zone).equals(today))
				.map(e -> TcSupport.view(e, name, s, now, false, plan))
				.toList();
		List<ScheduleShift> todayPlan = plan.stream().filter(sh -> sh.getStartsAt().atZone(zone).toLocalDate().equals(today)).toList();
		List<ShiftView> upcoming = plan.stream()
				.filter(sh -> sh.getEndsAt().isAfter(now) || sh.getStartsAt().atZone(zone).toLocalDate().equals(today))
				.limit(5)
				.map(sh -> ScheduleService.view(sh, name, zone))
				.toList();

		String state = open == null ? "OUT" : open.isOnBreak() ? "BREAK" : "IN";
		Instant since = open == null ? null : open.isOnBreak() ? open.getBreakStartedAt() : open.getClockIn();
		return new StatusView(state, since, open == null ? null : TcSupport.view(open, name, s, now, false, plan),
				todayMin, weekMin, weekOt, period.start(), period.end(), periodMin, tsStatus, todays,
				zone.getId(), s.isAllowManualEntries(), open == null || !open.isOnBreak() ? null
						: (open.getBreakType() == null ? TimeEntry.MEAL : open.getBreakType()),
				s.getRestBreakMinutes(), s.isRestBreakPaid(), s.getMealBreakMinutes(),
				open != null && needsMealCheck(open, s, now), upcoming,
				open == null ? earliestClockIn(s, todayPlan, now) : null);
	}

	private static TimeCalc.DayTotals empty(LocalDate d) {
		return new TimeCalc.DayTotals(d, 0, 0, 0, 0);
	}

	/* ── Who's working ──────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<NowRow> team(UserPrincipal p) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		TcSettings s = support.settings(org);
		ZoneId zone = TcSupport.zone(s);
		Instant now = Instant.now();
		LocalDate today = now.atZone(zone).toLocalDate();
		Set<UUID> exempt = support.exemptOn(org, today);
		LocalDate weekStart = TimeCalc.startOfWeek(today, TcSupport.rules(s).weekStart());

		Map<UUID, List<TimeEntry>> byUser = entries
				.findByOrganizationIdAndClockInGreaterThanEqualAndClockInLessThanOrderByClockInAsc(
						org, TcSupport.startOf(weekStart, zone), TcSupport.startOf(weekStart.plusDays(7), zone))
				.stream().collect(Collectors.groupingBy(TimeEntry::getUserId));
		Map<UUID, TimeEntry> openByUser = entries.findByOrganizationIdAndClockOutIsNull(org).stream()
				.collect(Collectors.toMap(TimeEntry::getUserId, e -> e, (a, b) -> a));
		Map<UUID, TcSupport.DayOff> offToday = new java.util.HashMap<>();
		support.timeOffAll(org, today, today).forEach((u, m) -> {
			if (m.containsKey(today)) {
				offToday.put(u, m.get(today));
			}
		});
		Map<UUID, List<ScheduleShift>> planByUser = schedule.between(org, null, today, today, zone).stream()
				.collect(Collectors.groupingBy(ScheduleShift::getUserId));

		List<NowRow> rows = new ArrayList<>();
		for (Member m : support.members(org).values()) {
			List<TimeEntry> list = new ArrayList<>(byUser.getOrDefault(m.userId(), List.of()));
			TimeEntry open = openByUser.get(m.userId());
			if (open != null && list.stream().noneMatch(e -> e.getId().equals(open.getId()))) {
				list.add(open);
			}
			TimeCalc.Rules rules = TcSupport.rulesFor(s, m.userId(), exempt);
			Map<LocalDate, TimeCalc.DayTotals> days = TimeCalc.days(list, rules, weekStart, weekStart.plusDays(6), now);
			long todayMin = days.getOrDefault(today, empty(today)).workedMinutes();
			long weekMin = days.values().stream().mapToLong(TimeCalc.DayTotals::workedMinutes).sum();
			String state = open == null ? "OUT" : open.isOnBreak() ? "BREAK" : "IN";
			Instant since = open == null ? lastOut(list) : open.isOnBreak() ? open.getBreakStartedAt() : open.getClockIn();
			boolean longShift = open != null && Duration.between(open.getClockIn(), now).compareTo(LONG_SHIFT) > 0;
			TcSupport.DayOff dayOff = offToday.get(m.userId());

			// Today's scheduled shift: the one running now, else the next one, else the last one.
			List<ScheduleShift> plan = planByUser.getOrDefault(m.userId(), List.of());
			ScheduleShift shift = plan.stream().filter(sh -> sh.getEndsAt().isAfter(now)).findFirst()
					.orElse(plan.isEmpty() ? null : plan.get(plan.size() - 1));
			long late = 0;
			boolean notIn = false;
			if (shift != null && dayOff == null) {
				List<TimeEntry> todays = list.stream().filter(e -> TimeCalc.workDate(e, zone).equals(today)).toList();
				TimeEntry punched = todays.stream().filter(e -> shift.equals(TcSupport.match(e, plan, zone))).findFirst().orElse(null);
				if (punched != null) {
					late = TcSupport.lateBy(punched.getClockIn(), shift.getStartsAt(), s.getLateGraceMinutes());
				} else if (open == null && now.isAfter(shift.getStartsAt()) && now.isBefore(shift.getEndsAt())) {
					late = TcSupport.lateBy(now, shift.getStartsAt(), s.getLateGraceMinutes());
					notIn = late > 0;
				}
			}
			rows.add(new NowRow(m.userId(), m.name(), m.role(), m.roleName(), state, since, todayMin, weekMin, longShift,
					dayOff == null ? null : String.join(", ", dayOff.labels()), shift == null ? null : shift.getStartsAt(),
					shift == null ? null : shift.getEndsAt(), late, notIn,
					open != null && open.isOnBreak() ? (open.getBreakType() == null ? TimeEntry.MEAL : open.getBreakType()) : null));
		}
		return rows;
	}

	private static Instant lastOut(List<TimeEntry> list) {
		return list.stream().map(TimeEntry::getClockOut).filter(o -> o != null).max(Instant::compareTo).orElse(null);
	}
}
