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

/** One person's pay period: day-by-day hours, overtime, time off, schedule, flags, and the approval workflow. */
@Service
public class TimesheetService {

	private final TimeEntryRepository entries;
	private final TimesheetRepository timesheets;
	private final TcSupport support;
	private final ScheduleService schedule;
	private final BalanceService balances;
	private final AlertService alerts;

	public TimesheetService(TimeEntryRepository entries, TimesheetRepository timesheets, TcSupport support, ScheduleService schedule,
			BalanceService balances, AlertService alerts) {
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
		t.setStatus(Timesheet.APPROVED);
		decide(p, t, note);
		timesheets.saveAndFlush(t);
		// PTO / sick hours earned from the approved worked time
		Detail d = detail(org, s, userId, m.name(), period, Instant.now(), true);
		balances.accrue(p, t, d.totals().regularMinutes() + d.totals().overtimeMinutes());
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
		Timesheet t = timesheets.findByOrganizationIdAndUserIdAndPeriodStart(org, userId, period.start())
				.orElseGet(() -> fresh(org, userId, period));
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
		ZoneId zone = TcSupport.zone(s);
		TimeCalc.Period period = TcSupport.period(s, periodStart == null ? LocalDate.now(zone) : periodStart);
		Instant now = Instant.now();

		Map<UUID, Timesheet> sheets = timesheets.findByOrganizationIdAndPeriodStart(org, period.start()).stream()
				.collect(Collectors.toMap(Timesheet::getUserId, t -> t, (a, b) -> a));
		Bulk bulk = bulk(org, s, period);

		List<TeamPeriodRow> rows = new ArrayList<>();
		for (Member m : support.members(org).values()) {
			Detail d = detail(s, m.userId(), m.name(), period, now, bulk);
			Timesheet t = sheets.get(m.userId());
			rows.add(new TeamPeriodRow(m.userId(), m.name(), m.role(), m.roleName(), t == null ? Timesheet.OPEN : t.getStatus(), d.totals(),
					d.hasOpen(), d.shifts(), t == null ? null : t.getSubmittedAt(), d.flags()));
		}
		return new TeamPeriodView(period.start(), period.end(), TcSupport.period(s, period.start().minusDays(1)).start(),
				period.end().plusDays(1), rows);
	}

	/* ── One person's period, worked out ────────────────────────────── */

	/** Everything loaded once for a whole team's period. */
	record Bulk(Map<UUID, List<TimeEntry>> entries, Map<UUID, List<ScheduleShift>> shifts,
			Map<UUID, Map<LocalDate, TcSupport.DayOff>> off, Set<UUID> exempt) {
	}

	record Detail(Map<LocalDate, TimeCalc.DayTotals> days, List<DayView> dayViews, Totals totals, Flags flags, boolean hasOpen,
			int shifts) {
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
					o == null ? 0 : o.minutes(), o == null ? List.of() : o.labels(), ev, dt.paidBreakMinutes(), scheduled, sv, missed));
		}
		Totals base = totals(days, off);
		Totals totals = new Totals(base.workedMinutes(), base.regularMinutes(), base.overtimeMinutes(), base.breakMinutes(),
				base.ptoMinutes(), base.paidMinutes(), base.paidBreakMinutes(), scheduledTotal);
		boolean open = list.stream().anyMatch(e -> e.isOpen() && inPeriod(e, period, zone));
		int shifts = (int) list.stream().filter(e -> inPeriod(e, period, zone)).count();
		return new Detail(days, dayViews, totals, new Flags(late, leftEarly, noShow, autoClosed, mealWaived, breakOver, edited), open, shifts);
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
		boolean canDecide = admin && (!self || "OWNER".equalsIgnoreCase(p.role()));
		return new TimesheetView(t == null ? null : t.getId(), subject, name, period.start(), period.end(), status,
				t == null ? null : t.getNote(), t == null ? null : t.getSubmittedAt(), t == null ? null : t.getDecidedAt(),
				t == null ? null : t.getDecidedByName(), d.dayViews(), d.totals(), d.hasOpen(), canEdit, canSubmit, canDecide, self,
				TcSupport.period(s, period.start().minusDays(1)).start(), period.end().plusDays(1), d.flags());
	}

	static Totals totals(Map<LocalDate, TimeCalc.DayTotals> days, Map<LocalDate, TcSupport.DayOff> off) {
		long worked = 0;
		long regular = 0;
		long ot = 0;
		long breaks = 0;
		long paidBreaks = 0;
		for (TimeCalc.DayTotals d : days.values()) {
			worked += d.workedMinutes();
			regular += d.regularMinutes();
			ot += d.overtimeMinutes();
			breaks += d.breakMinutes();
			paidBreaks += d.paidBreakMinutes();
		}
		long pto = off.entrySet().stream().filter(e -> days.containsKey(e.getKey())).mapToLong(e -> e.getValue().minutes()).sum();
		return new Totals(worked, regular, ot, breaks, pto, regular + ot + pto, paidBreaks, 0);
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
