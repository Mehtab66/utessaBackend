package com.crm.crm_backend.timeclock.application;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.DayView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.EntryView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.Flags;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.Member;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.ShiftView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.TeamPeriodRow;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.TeamPeriodView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.TimesheetView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.Totals;
import com.crm.crm_backend.timeclock.domain.ScheduleShift;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.domain.TimeEntry;
import com.crm.crm_backend.timeclock.domain.Timesheet;
import com.crm.crm_backend.timeclock.infrastructure.TimeEntryRepository;
import com.crm.crm_backend.timeclock.infrastructure.TimesheetRepository;
import com.crm.crm_backend.timeclock.infrastructure.PayPeriodRepository;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.AutoRunResult;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.FixView;

/** One person's pay period: day-by-day hours, overtime, time off, schedule, flags, and the approval workflow. */
@Service
public class TimesheetService {

	private final TimeEntryRepository entries;
	private final TimesheetRepository timesheets;
	private final TcSupport support;
	private final ScheduleService schedule;
	private final BalanceService balances;
	private final AlertService alerts;
	private final FixService fixes;
	private final PayPeriodRepository payPeriods;

	public TimesheetService(TimeEntryRepository entries, TimesheetRepository timesheets, TcSupport support, ScheduleService schedule,
			BalanceService balances, AlertService alerts, FixService fixes, PayPeriodRepository payPeriods) {
		this.fixes = fixes;
		this.payPeriods = payPeriods;
		this.entries = entries;
		this.timesheets = timesheets;
		this.support = support;
		this.schedule = schedule;
		this.balances = balances;
		this.alerts = alerts;
	}

	/* ── Reading ────────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public TimesheetView view(UserPrincipal p, UUID userId, LocalDate periodStart) {
		support.requireUseOrAdmin(p);
		UUID org = support.org(p);
		UUID subject = userId == null ? p.userId() : userId;
		boolean self = subject.equals(p.userId());
		if (!self) {
			support.requireAdmin(p);
		}
		Member member = self ? null : support.member(org, subject);
		TcSettings s = support.settings(org);
		TimeCalc.Period period = TcSupport.period(s, periodStart == null ? LocalDate.now(TcSupport.zone(s)) : periodStart);
		return build(p, org, s, subject, member == null ? support.name(subject) : member.name(), period);
	}

	/* ── Workflow ───────────────────────────────────────────────────── */

	@Transactional
	public TimesheetView submit(UserPrincipal p, LocalDate periodStart, String note) {
		support.require(p);
		UUID org = support.org(p);
		TcSettings s = support.settings(org);
		ZoneId zone = TcSupport.zone(s);
		TimeCalc.Period period = TcSupport.period(s, periodStart == null ? LocalDate.now(zone) : periodStart);
		if (period.start().isAfter(LocalDate.now(zone))) {
			throw ApiException.badRequest("That pay period hasn't started yet.");
		}
		requireNotClosed(org, period);
		Timesheet t = timesheets.findByOrganizationIdAndUserIdAndPeriodStart(org, p.userId(), period.start()).orElse(null);
		if (t != null && Timesheet.APPROVED.equals(t.getStatus())) {
			throw ApiException.conflict("This timesheet is already approved.");
		}
		if (t != null && Timesheet.SUBMITTED.equals(t.getStatus())) {
			throw ApiException.conflict("This timesheet is already waiting for approval.");
		}
		if (hasOpenShift(org, p.userId(), period, zone)) {
			throw ApiException.conflict("Clock out before submitting. A shift in this period is still running.");
		}
		if (t == null) {
			t = fresh(org, p.userId(), period);
		}
		t.setStatus(Timesheet.SUBMITTED);
		t.setSubmittedAt(Instant.now());
		t.setAutoDecided(false);
		t.setNote(TcSupport.clean(note, 1000));
		t.setDecidedAt(null);
		t.setDecidedBy(null);
		t.setDecidedByName(null);
		timesheets.save(t);
		String name = support.name(p.userId());
		alerts.notifyManagers(org, p.userId(), new AlertService.Alert("TIMESHEET_SUBMITTED",
				name + " submitted a timesheet", "Pay period " + period.start() + " to " + period.end() + " is waiting for your approval.",
				"/app/timeclock/approvals?period=" + period.start()));
		return build(p, org, s, p.userId(), name, period);
	}

	@Transactional
	public TimesheetView approve(UserPrincipal p, UUID userId, LocalDate periodStart, String note) {
		UUID org = support.org(p);
		if (userId == null || periodStart == null) {
			throw ApiException.badRequest("Choose whose timesheet and which pay period.");
		}
		support.requireMayDecideFor(p, userId);
		Member m = support.member(org, userId);
		TcSettings s = support.settings(org);
		ZoneId zone = TcSupport.zone(s);
		TimeCalc.Period period = TcSupport.period(s, periodStart);
		if (hasOpenShift(org, userId, period, zone)) {
			throw ApiException.conflict(m.name() + " is still clocked in on a shift in this period. Close that shift first.");
		}
		Timesheet t = timesheets.findByOrganizationIdAndUserIdAndPeriodStart(org, userId, period.start())
				.orElseGet(() -> fresh(org, userId, period));
		requireNotClosed(org, period);
		t.setStatus(Timesheet.APPROVED);
		t.setAutoDecided(false);
		decide(p, t, note);
		timesheets.saveAndFlush(t);
		// PTO / sick hours earned from the approved worked time
		Detail d = detail(org, s, userId, m.name(), period, Instant.now(), true);
		balances.accrue(p, t, d.totals().workPaidMinutes());
		if (!userId.equals(p.userId())) {
			alerts.notify(org, userId, new AlertService.Alert("TIMESHEET_APPROVED", "Your timesheet was approved",
					support.name(p.userId()) + " approved your timesheet for " + period.start() + " to " + period.end() + ".",
					"/app/timeclock/timesheet?period=" + period.start()));
		}
		return build(p, org, s, userId, m.name(), period);
	}

	/** Sends a timesheet back to the employee (also reopens an approved one). A note is required. */
	@Transactional
	public TimesheetView reject(UserPrincipal p, UUID userId, LocalDate periodStart, String note) {
		UUID org = support.org(p);
		if (userId == null || periodStart == null) {
			throw ApiException.badRequest("Choose whose timesheet and which pay period.");
		}
		support.requireMayDecideFor(p, userId);
		Member m = support.member(org, userId);
		String why = TcSupport.clean(note, 1000);
		if (why == null) {
			throw ApiException.badRequest("Tell them what needs fixing.");
		}
		TcSettings s = support.settings(org);
		TimeCalc.Period period = TcSupport.period(s, periodStart);
		requireNotClosed(org, period);
		Timesheet t = timesheets.findByOrganizationIdAndUserIdAndPeriodStart(org, userId, period.start())
				.orElseGet(() -> fresh(org, userId, period));
		t.setAutoDecided(false);
		boolean wasApproved = Timesheet.APPROVED.equals(t.getStatus());
		t.setStatus(Timesheet.REJECTED);
		decide(p, t, note);
		timesheets.save(t);
		if (wasApproved) {
			balances.reverse(t);
		}
		if (!userId.equals(p.userId())) {
			alerts.notify(org, userId, new AlertService.Alert("TIMESHEET_REJECTED", "Your timesheet was sent back",
					support.name(p.userId()) + ": " + why, "/app/timeclock/timesheet?period=" + period.start()));
		}
		return build(p, org, s, userId, m.name(), period);
	}

	@Transactional(readOnly = true)
	public TeamPeriodView team(UserPrincipal p, LocalDate periodStart) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		TcSettings s = support.settings(org);
		TimeCalc.Period period = TcSupport.period(s, periodStart == null ? LocalDate.now(TcSupport.zone(s)) : periodStart);
		return team(p, org, s, period);
	}

	/** The team's period with no access check (closing a period, automatic runs). */
	TeamPeriodView teamFor(UUID org, TimeCalc.Period period) {
		return team(null, org, support.settings(org), period);
	}

	private TeamPeriodView team(UserPrincipal p, UUID org, TcSettings s, TimeCalc.Period period) {
		ZoneId zone = TcSupport.zone(s);
		Instant now = Instant.now();

		Map<UUID, Timesheet> sheets = timesheets.findByOrganizationIdAndPeriodStart(org, period.start()).stream()
				.collect(Collectors.toMap(Timesheet::getUserId, t -> t, (a, b) -> a));
		Bulk bulk = bulk(org, s, period);
		Map<UUID, Long> pending = fixes.pendingCounts(org, period.start(), period.end(), zone);

		List<TeamPeriodRow> rows = new ArrayList<>();
		for (Member m : support.members(org).values()) {
			Detail d = detail(s, m.userId(), m.name(), period, now, bulk);
			Timesheet t = sheets.get(m.userId());
			long fixCount = pending.getOrDefault(m.userId(), 0L);
			rows.add(new TeamPeriodRow(m.userId(), m.name(), m.role(), m.roleName(), t == null ? Timesheet.OPEN : t.getStatus(), d.totals(),
					d.hasOpen(), d.shifts(), t == null ? null : t.getSubmittedAt(), d.flags(), t != null && t.isAutoDecided(),
					issues(d, fixCount), (int) fixCount));
		}
		return new TeamPeriodView(period.start(), period.end(), TcSupport.period(s, period.start().minusDays(1)).start(),
				period.end().plusDays(1), rows,
				payPeriods.findByOrganizationIdAndPeriodStart(org, period.start()).map(PayPeriodService::view).orElse(null),
				p == null ? List.of() : fixes.inRange(p, org, null, period.start(), period.end(), true));
	}

	/* ── One person's period, worked out ────────────────────────────── */

	/** Everything loaded once for a whole team's period. */
	record Bulk(Map<UUID, List<TimeEntry>> entries, Map<UUID, List<ScheduleShift>> shifts,
			Map<UUID, Map<LocalDate, TcSupport.DayOff>> off, Set<UUID> exempt) {
	}

	record Detail(Map<LocalDate, TimeCalc.DayTotals> days, List<DayView> dayViews, Totals totals, Flags flags, boolean hasOpen,
			int shifts, int selfEdited) {
	}

	Bulk bulk(UUID org, TcSettings s, TimeCalc.Period period) {
		ZoneId zone = TcSupport.zone(s);
		TimeCalc.Rules rules = TcSupport.rules(s);
		return new Bulk(
				entriesFor(org, null, period, rules, zone).stream().collect(Collectors.groupingBy(TimeEntry::getUserId)),
				schedule.between(org, null, period.start().minusDays(1), period.end().plusDays(1), zone).stream()
						.collect(Collectors.groupingBy(ScheduleShift::getUserId)),
				support.timeOffAll(org, period.start(), period.end()),
				support.exemptOn(org, period.end()));
	}

	Detail detail(UUID org, TcSettings s, UUID user, String name, TimeCalc.Period period, Instant now, boolean locked) {
		ZoneId zone = TcSupport.zone(s);
		Bulk one = new Bulk(
				Map.of(user, entriesFor(org, user, period, TcSupport.rules(s), zone)),
				Map.of(user, schedule.between(org, user, period.start().minusDays(1), period.end().plusDays(1), zone)),
				Map.of(user, support.timeOff(org, user, period.start(), period.end())),
				support.exemptOn(org, period.end()));
		return detail(s, user, name, period, now, one, locked);
	}

	Detail detail(TcSettings s, UUID user, String name, TimeCalc.Period period, Instant now, Bulk bulk) {
		return detail(s, user, name, period, now, bulk, true);
	}

	private Detail detail(TcSettings s, UUID user, String name, TimeCalc.Period period, Instant now, Bulk bulk, boolean locked) {
		ZoneId zone = TcSupport.zone(s);
		TimeCalc.Rules rules = TcSupport.rulesFor(s, user, bulk.exempt());
		List<TimeEntry> list = bulk.entries().getOrDefault(user, List.of());
		List<ScheduleShift> plan = bulk.shifts().getOrDefault(user, List.of());
		Map<LocalDate, TcSupport.DayOff> off = bulk.off().getOrDefault(user, Map.of());
		Map<LocalDate, TimeCalc.DayTotals> days = TimeCalc.days(list, rules, period.start(), period.end(), now);

		Map<LocalDate, List<EntryView>> entryViews = list.stream()
				.filter(e -> inPeriod(e, period, zone))
				.map(e -> TcSupport.view(e, name, s, now, locked, plan))
				.collect(Collectors.groupingBy(EntryView::workDate));
		Map<LocalDate, List<ScheduleShift>> planByDay = plan.stream()
				.collect(Collectors.groupingBy(sh -> sh.getStartsAt().atZone(zone).toLocalDate()));

		int late = 0, leftEarly = 0, noShow = 0, autoClosed = 0, mealWaived = 0, breakOver = 0, edited = 0;
		long scheduledTotal = 0;
		List<DayView> dayViews = new ArrayList<>();
		for (LocalDate d = period.start(); !d.isAfter(period.end()); d = d.plusDays(1)) {
			TimeCalc.DayTotals dt = days.get(d);
			TcSupport.DayOff o = off.get(d);
			List<EntryView> ev = entryViews.getOrDefault(d, List.of());
			List<ScheduleShift> dayPlan = planByDay.getOrDefault(d, List.of());
			List<ShiftView> sv = dayPlan.stream().map(sh -> ScheduleService.view(sh, name, zone)).toList();
			long scheduled = sv.stream().mapToLong(ShiftView::minutes).sum();
			scheduledTotal += scheduled;
			boolean missed = ev.isEmpty() && o == null && dayPlan.stream().anyMatch(sh -> sh.getEndsAt().isBefore(now));
			if (missed) {
				noShow++;
			}
			for (EntryView e : ev) {
				late += e.lateMinutes() > 0 ? 1 : 0;
				leftEarly += e.leftEarlyMinutes() > 0 ? 1 : 0;
				autoClosed += e.autoClosed() ? 1 : 0;
				mealWaived += e.mealWaived() ? 1 : 0;
				breakOver += e.breakOverMinutes() > 0 ? 1 : 0;
				edited += e.edited() ? 1 : 0;
			}
			dayViews.add(new DayView(d, dt.workedMinutes(), dt.regularMinutes(), dt.overtimeMinutes(), dt.breakMinutes(),
					o == null ? 0 : o.minutes(), o == null ? List.of() : o.labels(), ev, dt.paidBreakMinutes(), scheduled, sv, missed,
					dt.doubleTimeMinutes()));
		}
		Totals base = totals(days, off);
		Totals totals = new Totals(base.workedMinutes(), base.regularMinutes(), base.overtimeMinutes(), base.breakMinutes(),
				base.ptoMinutes(), base.paidMinutes(), base.paidBreakMinutes(), scheduledTotal, base.doubleTimeMinutes());
		boolean open = list.stream().anyMatch(e -> e.isOpen() && inPeriod(e, period, zone));
		int shifts = (int) list.stream().filter(e -> inPeriod(e, period, zone)).count();
		// changed by the person themself (not a manager, not an approved fix)
		int selfEdited = (int) list.stream()
				.filter(e -> inPeriod(e, period, zone) && e.isEdited() && user.equals(e.getUpdatedBy())).count();
		return new Detail(days, dayViews, totals, new Flags(late, leftEarly, noShow, autoClosed, mealWaived, breakOver, edited), open, shifts,
				selfEdited);
	}

	private TimesheetView build(UserPrincipal p, UUID org, TcSettings s, UUID subject, String name, TimeCalc.Period period) {
		ZoneId zone = TcSupport.zone(s);
		Timesheet t = timesheets.findByOrganizationIdAndUserIdAndPeriodStart(org, subject, period.start()).orElse(null);
		String status = t == null ? Timesheet.OPEN : t.getStatus();
		boolean self = subject.equals(p.userId());
		boolean admin = support.isAdmin(p);
		boolean canEdit = !Timesheet.APPROVED.equals(status)
				&& (admin || (self && s.isAllowManualEntries() && !Timesheet.SUBMITTED.equals(status)));
		Detail d = detail(org, s, subject, name, period, Instant.now(), !canEdit);
		boolean started = !period.start().isAfter(LocalDate.now(zone));
		boolean canSubmit = self && started && !d.hasOpen()
				&& (Timesheet.OPEN.equals(status) || Timesheet.REJECTED.equals(status));
		boolean closed = support.periodClosed(org, period.start());
		boolean canDecide = admin && !closed && (!self || "OWNER".equalsIgnoreCase(p.role()));
		List<FixView> fixList = fixes.inRange(p, org, subject, period.start(), period.end(), false);
		long pendingFixes = fixList.stream().filter(f -> "PENDING".equals(f.status())).count();
		boolean canAskFix = self && started && !closed && !Timesheet.APPROVED.equals(status);
		return new TimesheetView(t == null ? null : t.getId(), subject, name, period.start(), period.end(), status,
				t == null ? null : t.getNote(), t == null ? null : t.getSubmittedAt(), t == null ? null : t.getDecidedAt(),
				t == null ? null : t.getDecidedByName(), d.dayViews(), d.totals(), d.hasOpen(), canEdit && !closed, canSubmit && !closed,
				canDecide, self, TcSupport.period(s, period.start().minusDays(1)).start(), period.end().plusDays(1), d.flags(),
				t != null && t.isAutoDecided(), issues(d, pendingFixes), fixList, closed, canAskFix);
	}

	static Totals totals(Map<LocalDate, TimeCalc.DayTotals> days, Map<LocalDate, TcSupport.DayOff> off) {
		long worked = 0;
		long regular = 0;
		long ot = 0;
		long breaks = 0;
		long paidBreaks = 0;
		long dt = 0;
		for (TimeCalc.DayTotals d : days.values()) {
			dt += d.doubleTimeMinutes();
			worked += d.workedMinutes();
			regular += d.regularMinutes();
			ot += d.overtimeMinutes();
			breaks += d.breakMinutes();
			paidBreaks += d.paidBreakMinutes();
		}
		long pto = off.entrySet().stream().filter(e -> days.containsKey(e.getKey())).mapToLong(e -> e.getValue().minutes()).sum();
		return new Totals(worked, regular, ot, breaks, pto, regular + ot + dt + pto, paidBreaks, 0, dt);
	}

	/** What a manager should check before this timesheet is paid. Empty = it can be approved automatically. */
	static List<String> issues(Detail d, long pendingFixes) {
		List<String> out = new ArrayList<>();
		Flags f = d.flags();
		if (d.hasOpen()) {
			out.add("Still clocked in");
		}
		if (f.autoClosed() > 0) {
			out.add(count(f.autoClosed(), "shift was", "shifts were") + " clocked out automatically");
		}
		if (pendingFixes > 0) {
			out.add(count((int) pendingFixes, "time fix is", "time fixes are") + " waiting");
		}
		if (f.noShow() > 0) {
			out.add("Missed " + count(f.noShow(), "scheduled shift", "scheduled shifts"));
		}
		if (d.selfEdited() > 0) {
			out.add("Changed " + count(d.selfEdited(), "shift", "shifts") + " by hand");
		}
		if (f.mealWaived() > 0) {
			out.add("Worked through " + count(f.mealWaived(), "meal break", "meal breaks"));
		}
		int zero = 0;
		int shortShifts = 0;
		for (DayView day : d.dayViews()) {
			for (EntryView e : day.entries()) {
				if (e.clockOut() == null) {
					continue;
				}
				if (e.workedMinutes() <= 0) {
					zero++;
				} else if (e.workedMinutes() < 5) {
					shortShifts++;
				}
			}
		}
		if (zero > 0) {
			out.add(count(zero, "shift is", "shifts are") + " 0 minutes");
		}
		if (shortShifts > 0) {
			out.add(count(shortShifts, "shift is", "shifts are") + " very short");
		}
		return out;
	}

	private static String count(int n, String one, String many) {
		return n + " " + (n == 1 ? one : many);
	}

	/* ── Automatic submit and approve ───────────────────────────────── */

	/**
	 * After a pay period ends (plus the grace time): open timesheets are sent in for people, and every
	 * timesheet with nothing to check is approved. The rest wait for a manager, who gets one alert.
	 * Runs again later, so a timesheet is approved as soon as its last problem is fixed.
	 */
	@Transactional
	public AutoRunResult autoDecide(UUID org, TimeCalc.Period period, Instant now) {
		TcSettings s = support.settings(org);
		if ((!s.isAutoSubmitTimesheets() && !s.isAutoApproveTimesheets()) || support.periodClosed(org, period.start())) {
			return new AutoRunResult(0, 0, 0, false);
		}
		ZoneId zone = TcSupport.zone(s);
		Map<UUID, Timesheet> sheets = timesheets.findByOrganizationIdAndPeriodStart(org, period.start()).stream()
				.collect(Collectors.toMap(Timesheet::getUserId, t -> t, (a, b) -> a));
		Bulk bulk = bulk(org, s, period);
		Map<UUID, Long> pending = fixes.pendingCounts(org, period.start(), period.end(), zone);
		String range = TimeText.range(period.start(), period.end());
		int submitted = 0;
		int approved = 0;
		int look = 0;
		for (Member m : support.members(org).values()) {
			Detail d = detail(s, m.userId(), m.name(), period, now, bulk);
			if (d.shifts() == 0 && d.totals().ptoMinutes() == 0) {
				continue; // nothing to pay
			}
			Timesheet t = sheets.get(m.userId());
			String status = t == null ? Timesheet.OPEN : t.getStatus();
			if (Timesheet.APPROVED.equals(status) || Timesheet.REJECTED.equals(status)) {
				continue; // done, or waiting on the person
			}
			List<String> issues = issues(d, pending.getOrDefault(m.userId(), 0L));
			if (t == null) {
				t = fresh(org, m.userId(), period);
			}
			if (Timesheet.OPEN.equals(status)) {
				if (!s.isAutoSubmitTimesheets() || d.hasOpen()) {
					look += d.hasOpen() ? 1 : 0;
					continue;
				}
				t.setStatus(Timesheet.SUBMITTED);
				t.setSubmittedAt(now);
				t.setAutoDecided(true);
				submitted++;
			}
			if (s.isAutoApproveTimesheets() && issues.isEmpty()) {
				t.setStatus(Timesheet.APPROVED);
				t.setDecidedBy(null);
				t.setDecidedByName(FixService.SYSTEM);
				t.setDecidedAt(now);
				t.setAutoDecided(true);
				t.setIssues(new ArrayList<>());
				timesheets.saveAndFlush(t);
				balances.accrue(null, t, d.totals().workPaidMinutes());
				alerts.notify(org, m.userId(), new AlertService.Alert("TIMESHEET_APPROVED", "Your timesheet was approved",
						"Your timesheet for " + range + " had nothing to check, so it was approved automatically.",
						"/app/timeclock/timesheet?period=" + period.start()));
				approved++;
			} else {
				boolean justSent = t.getId() == null || Timesheet.OPEN.equals(status);
				t.setIssues(new ArrayList<>(issues));
				timesheets.saveAndFlush(t);
				if (justSent) {
					alerts.notify(org, m.userId(), new AlertService.Alert("TIMESHEET_SUBMITTED", "Your timesheet was sent in",
							"The pay period " + range + " ended, so your timesheet was sent to your manager for you.",
							"/app/timeclock/timesheet?period=" + period.start()));
				}
				look++;
			}
		}
		if (look > 0) {
			alerts.notifyManagers(org, null, new AlertService.Alert("TIMESHEETS_TO_CHECK",
					look == 1 ? "1 timesheet needs a look" : look + " timesheets need a look",
					"Pay period " + range + ": " + (approved > 0 ? approved + " approved automatically. " : "")
							+ "The rest have something to check, like a missed clock-out or a time fix.",
					"/app/timeclock/approvals?period=" + period.start(), "TS_CHECK:" + period.start()));
		}
		return new AutoRunResult(submitted, approved, look, false);
	}

	private void requireNotClosed(UUID org, TimeCalc.Period period) {
		if (support.periodClosed(org, period.start())) {
			throw ApiException.conflict("This pay period is closed and went to payroll. Reopen the period first.");
		}
	}

	/** Shifts for the whole workweeks around the period (needed for weekly overtime), plus any open shift. */
	List<TimeEntry> entriesFor(UUID org, UUID user, TimeCalc.Period period, TimeCalc.Rules rules, ZoneId zone) {
		LocalDate from = TimeCalc.startOfWeek(period.start(), rules.weekStart());
		LocalDate to = TimeCalc.startOfWeek(period.end(), rules.weekStart()).plusDays(7);
		Instant a = TcSupport.startOf(from, zone);
		Instant b = TcSupport.startOf(to, zone);
		return user == null
				? entries.findByOrganizationIdAndClockInGreaterThanEqualAndClockInLessThanOrderByClockInAsc(org, a, b)
				: entries.findByOrganizationIdAndUserIdAndClockInGreaterThanEqualAndClockInLessThanOrderByClockInAsc(org, user, a, b);
	}

	private boolean hasOpenShift(UUID org, UUID user, TimeCalc.Period period, ZoneId zone) {
		return entries.findFirstByOrganizationIdAndUserIdAndClockOutIsNull(org, user)
				.map(e -> inPeriod(e, period, zone))
				.orElse(false);
	}

	static boolean inPeriod(TimeEntry e, TimeCalc.Period period, ZoneId zone) {
		LocalDate d = TimeCalc.workDate(e, zone);
		return !d.isBefore(period.start()) && !d.isAfter(period.end());
	}

	private Timesheet fresh(UUID org, UUID user, TimeCalc.Period period) {
		Timesheet t = new Timesheet();
		t.setOrganizationId(org);
		t.setUserId(user);
		t.setPeriodStart(period.start());
		t.setPeriodEnd(period.end());
		return t;
	}

	private void decide(UserPrincipal p, Timesheet t, String note) {
		t.setDecidedBy(p.userId());
		t.setDecidedByName(support.name(p.userId()));
		t.setDecidedAt(Instant.now());
		String n = TcSupport.clean(note, 1000);
		if (n != null) {
			t.setNote(n);
		}
	}
}
