package com.crm.crm_backend.timeclock.application;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.AutoRunResult;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.Member;
import com.crm.crm_backend.timeclock.domain.ScheduleShift;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.domain.TimeEntry;
import com.crm.crm_backend.timeclock.infrastructure.EntryFixRepository;
import com.crm.crm_backend.timeclock.infrastructure.TimeEntryRepository;

/**
 * Payroll work nobody should have to do by hand, for every practice every few minutes:
 * <ul>
 * <li>after a pay period ends (plus the grace time) timesheets are sent in, clean ones approved, and the
 * period closed once nothing is left;</li>
 * <li>warnings before someone reaches weekly overtime (and when the schedule will push them into it);</li>
 * <li>a short summary of last week for managers every Monday (or the practice's first day of the week).</li>
 * </ul>
 */
@Component
public class PayrollJobs {

	private static final Logger log = LoggerFactory.getLogger(PayrollJobs.class);

	private final TimeEntryRepository entries;
	private final EntryFixRepository fixes;
	private final TcSupport support;
	private final TimesheetService timesheets;
	private final PayPeriodService periods;
	private final ScheduleService schedule;
	private final AlertService alerts;
	private final AttendanceService attendance;
	private final TransactionTemplate tx;
	private final AtomicBoolean running = new AtomicBoolean(false);

	public PayrollJobs(TimeEntryRepository entries, EntryFixRepository fixes, TcSupport support, TimesheetService timesheets,
			PayPeriodService periods, ScheduleService schedule, AlertService alerts, AttendanceService attendance, TransactionTemplate tx) {
		this.attendance = attendance;
		this.entries = entries;
		this.fixes = fixes;
		this.support = support;
		this.timesheets = timesheets;
		this.periods = periods;
		this.schedule = schedule;
		this.alerts = alerts;
		this.tx = tx;
	}

	@ScheduledJob(key = "payroll", name = "Payroll", group = "Time Clock", every = "${timeclock.payroll-jobs-interval-ms:900000}",
			about = "Closes pay periods, warns about overtime and sends the weekly summary.")
	public void run() {
		if (!running.compareAndSet(false, true)) {
			return;
		}
		try {
			Instant now = Instant.now();
			for (UUID org : entries.organizationsSince(now.minus(60, ChronoUnit.DAYS))) {
				if (support.moduleOn(org)) {
					runFor(org, now);
				}
			}
		} finally {
			running.set(false);
		}
	}

	/** Every automatic step for one practice; each in its own transaction so one failure doesn't stop the rest. */
	public void runFor(UUID org, Instant now) {
		step(org, "timesheets", () -> closeOut(org, now));
		step(org, "overtime warnings", () -> overtimeWarnings(org, now));
		step(org, "weekly summary", () -> weeklySummary(org, now));
		step(org, "attendance points", () -> attendance.run(org, now));
	}

	private void step(UUID org, String what, Runnable r) {
		try {
			tx.executeWithoutResult(st -> r.run());
			JobRun.ok(1);
		} catch (RuntimeException ex) {
			JobRun.problem(org, ex);
			log.warn("Time Clock {} failed for practice {}: {}", what, org, ex.getMessage());
		}
	}

	/* ── After the pay period ───────────────────────────────────────── */

	/** The latest pay period whose grace time has passed. */
	static TimeCalc.Period duePeriod(TcSettings s, Instant now) {
		ZoneId zone = TcSupport.zone(s);
		TimeCalc.Period current = TcSupport.period(s, now.atZone(zone).toLocalDate());
		TimeCalc.Period last = TcSupport.period(s, current.start().minusDays(1));
		Instant due = TcSupport.startOf(last.end().plusDays(1), zone).plus(Duration.ofHours(s.getTimesheetGraceHours()));
		return now.isBefore(due) ? TcSupport.period(s, last.start().minusDays(1)) : last;
	}

	public AutoRunResult closeOut(UUID org, Instant now) {
		TcSettings s = support.settings(org);
		TimeCalc.Period period = duePeriod(s, now);
		AutoRunResult r = timesheets.autoDecide(org, period, now);
		boolean closed = periods.closeIfReady(org, period);
		return new AutoRunResult(r.submitted(), r.approved(), r.needLook(), closed);
	}

	/* ── Overtime warnings ──────────────────────────────────────────── */

	/** Returns how many alerts were sent (people warned about). */
	public int overtimeWarnings(UUID org, Instant now) {
		TcSettings s = support.settings(org);
		if (s.getWeeklyOtHours() == null || s.getOtWarningHours() == null) {
			return 0;
		}
		ZoneId zone = TcSupport.zone(s);
		TimeCalc.Rules rules = TcSupport.rules(s);
		long limit = minutes(s.getWeeklyOtHours());
		long warnAt = limit - minutes(s.getOtWarningHours());
		LocalDate today = now.atZone(zone).toLocalDate();
		LocalDate week = TimeCalc.startOfWeek(today, rules.weekStart());
		Map<UUID, List<TimeEntry>> byUser = entries.findByOrganizationIdAndClockInGreaterThanEqualAndClockInLessThanOrderByClockInAsc(org,
				TcSupport.startOf(week, zone), TcSupport.startOf(week.plusDays(7), zone)).stream()
				.collect(Collectors.groupingBy(TimeEntry::getUserId));
		Map<UUID, List<ScheduleShift>> plan = schedule.between(org, null, today, week.plusDays(6), zone).stream()
				.filter(sh -> sh.getEndsAt().isAfter(now))
				.collect(Collectors.groupingBy(ScheduleShift::getUserId));
		Set<UUID> exempt = support.exemptOn(org, today);
		Map<UUID, Member> members = support.members(org);
		String limitText = hours(limit);
		int sent = 0;
		for (Member m : members.values()) {
			if (exempt.contains(m.userId())) {
				continue;
			}
			long worked = byUser.getOrDefault(m.userId(), List.of()).stream()
					.mapToLong(e -> TimeCalc.workedMinutes(e, now, rules)).sum();
			long ahead = plan.getOrDefault(m.userId(), List.of()).stream()
					.mapToLong(sh -> Duration.between(sh.getStartsAt().isAfter(now) ? sh.getStartsAt() : now, sh.getEndsAt()).toMinutes())
					.sum();
			String ref = ":" + week + ":" + m.userId();
			String link = "/app/timeclock/schedule";
			if (worked >= limit) {
				alerts.notifyManagers(org, m.userId(), new AlertService.Alert("OT_REACHED", m.name() + " is now in overtime",
						m.name() + " has worked " + hours(worked) + "h this week. Hours past " + limitText + "h are paid as overtime.",
						link, "OT_HIT" + ref));
				sent++;
			} else if (worked >= warnAt) {
				alerts.notifyManagers(org, m.userId(), new AlertService.Alert("OT_NEAR", m.name() + " is close to overtime",
						m.name() + " has worked " + hours(worked) + "h this week. Overtime starts at " + limitText + "h.", link,
						"OT_NEAR" + ref));
				alerts.notify(org, m.userId(), new AlertService.Alert("OT_NEAR", "You're close to overtime",
						"You've worked " + hours(worked) + "h this week. Overtime starts at " + limitText
								+ "h. Check with your manager before working extra.",
						"/app/timeclock/timesheet", "OT_NEAR" + ref));
				sent++;
			} else if (worked + ahead > limit) {
				alerts.notifyManagers(org, null, new AlertService.Alert("OT_PLANNED", m.name() + " is scheduled into overtime",
						"With the rest of this week's shifts, " + m.name() + " will reach " + hours(worked + ahead) + "h (overtime after "
								+ limitText + "h). Move or give away a shift to avoid it.",
						link, "OT_PLAN" + ref));
				sent++;
			}
		}
		return sent;
	}

	/* ── Monday summary ─────────────────────────────────────────────── */

	/** Returns true when the summary went out. */
	public boolean weeklySummary(UUID org, Instant now) {
		TcSettings s = support.settings(org);
		if (!s.isWeeklySummary()) {
			return false;
		}
		ZoneId zone = TcSupport.zone(s);
		TimeCalc.Rules rules = TcSupport.rules(s);
		var local = now.atZone(zone);
		if (local.getDayOfWeek() != rules.weekStart() || local.getHour() < 7) {
			return false;
		}
		LocalDate lastWeek = TimeCalc.startOfWeek(local.toLocalDate(), rules.weekStart()).minusDays(7);
		TimeCalc.Period week = new TimeCalc.Period(lastWeek, lastWeek.plusDays(6));
		TimesheetService.Bulk bulk = timesheets.bulk(org, s, week);
		long worked = 0;
		long ot = 0;
		int late = 0;
		int missed = 0;
		int autoClosed = 0;
		List<String[]> top = new ArrayList<>();
		for (Member m : support.members(org).values()) {
			TimesheetService.Detail d = timesheets.detail(s, m.userId(), m.name(), week, now, bulk);
			long w = d.totals().workPaidMinutes();
			worked += w;
			ot += d.totals().overtimeMinutes() + d.totals().doubleTimeMinutes();
			late += d.flags().late();
			missed += d.flags().noShow();
			autoClosed += d.flags().autoClosed();
			if (w > 0) {
				top.add(new String[] { m.name(), String.valueOf(w) });
			}
		}
		if (worked == 0) {
			return false;
		}
		top.sort(Comparator.comparingLong((String[] a) -> Long.parseLong(a[1])).reversed());
		int waiting = fixes.findByOrganizationIdAndStatusOrderByCreatedAtAsc(org, "PENDING").size();
		StringBuilder b = new StringBuilder();
		b.append(TimeText.range(week.start(), week.end())).append(": ").append(hours(worked)).append("h worked");
		b.append(ot > 0 ? ", " + hours(ot) + "h overtime" : ", no overtime");
		if (late > 0) {
			b.append(", ").append(late).append(late == 1 ? " late clock-in" : " late clock-ins");
		}
		if (missed > 0) {
			b.append(", ").append(missed).append(missed == 1 ? " missed shift" : " missed shifts");
		}
		if (autoClosed > 0) {
			b.append(", ").append(autoClosed).append(autoClosed == 1 ? " missed clock-out" : " missed clock-outs");
		}
		b.append(". Most hours: ").append(top.stream().limit(3).map(a -> a[0] + " " + hours(Long.parseLong(a[1])) + "h")
				.collect(Collectors.joining(", "))).append('.');
		if (waiting > 0) {
			b.append(' ').append(waiting).append(waiting == 1 ? " time fix is waiting for you." : " time fixes are waiting for you.");
		}
		alerts.notifyManagers(org, null, new AlertService.Alert("WEEKLY_SUMMARY", "Last week at a glance", b.toString(),
				"/app/timeclock/approvals", "WEEK_SUM:" + lastWeek));
		return true;
	}

	/* ── Helpers ────────────────────────────────────────────────────── */

	private static long minutes(BigDecimal hours) {
		return hours.multiply(BigDecimal.valueOf(60)).longValue();
	}

	private static String hours(long minutes) {
		return BigDecimal.valueOf(minutes).divide(BigDecimal.valueOf(60), 1, java.math.RoundingMode.HALF_UP).stripTrailingZeros()
				.toPlainString();
	}
}
