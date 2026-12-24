package com.crm.crm_backend.timeclock.application;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;
import com.crm.crm_backend.timeclock.domain.ScheduleShift;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.domain.TimeEntry;
import com.crm.crm_backend.timeclock.infrastructure.TimeEntryRepository;

/**
 * Background checks for every practice, every few minutes:
 * <ul>
 * <li>closes shifts left open past the practice's limit (missed clock-out) and tells the person and managers;</li>
 * <li>tells managers (and the person) when someone hasn't clocked in for a scheduled shift.</li>
 * </ul>
 */
@Configuration
public class TimeClockJobs {

	private static final Logger log = LoggerFactory.getLogger(TimeClockJobs.class);

	private final TimeEntryRepository entries;
	private final TcSupport support;
	private final EntryAuditor audit;
	private final AlertService alerts;
	private final ScheduleService schedule;
	private final TransactionTemplate tx;
	private final AtomicBoolean running = new AtomicBoolean(false);

	public TimeClockJobs(TimeEntryRepository entries, TcSupport support, EntryAuditor audit, AlertService alerts, ScheduleService schedule,
			TransactionTemplate tx) {
		this.entries = entries;
		this.support = support;
		this.audit = audit;
		this.alerts = alerts;
		this.schedule = schedule;
		this.tx = tx;
	}

	@ScheduledJob(key = "clock-outs-and-late", name = "Missed clock-outs and late staff", group = "Time Clock", every = "${timeclock.jobs-interval-ms:120000}",
			about = "Closes shifts left open and warns when somebody has not clocked in.")
	public void run() {
		if (!running.compareAndSet(false, true)) {
			return;
		}
		try {
			Instant now = Instant.now();
			closeForgottenShifts(now);
			alertLate(now);
		} finally {
			running.set(false);
		}
	}

	/* ── Missed clock-outs ──────────────────────────────────────────── */

	/** Closes open shifts older than the practice's limit. Returns how many were closed. */
	public int closeForgottenShifts(Instant now) {
		int closed = 0;
		for (TimeEntry open : entries.findByClockOutIsNull()) {
			try {
				Boolean done = tx.execute(st -> closeIfForgotten(open.getId(), now));
				if (Boolean.TRUE.equals(done)) {
					closed++;
					JobRun.ok(1);
				}
			} catch (RuntimeException ex) {
				JobRun.problem(open.getOrganizationId(), ex);
				log.warn("Automatic clock-out failed for shift {}: {}", open.getId(), ex.getMessage());
			}
		}
		return closed;
	}

	private boolean closeIfForgotten(UUID id, Instant now) {
		TimeEntry e = entries.findById(id).orElse(null);
		if (e == null || !e.isOpen() || !support.moduleOn(e.getOrganizationId())) {
			return false;
		}
		TcSettings s = support.settings(e.getOrganizationId());
		BigDecimal limitHours = s.getAutoClockOutHours();
		if (limitHours == null) {
			return false;
		}
		Duration limit = Duration.ofMinutes(limitHours.multiply(BigDecimal.valueOf(60)).longValue());
		Instant cutoff = e.getClockIn().plus(limit);
		if (now.isBefore(cutoff)) {
			return false;
		}
		ZoneId zone = TcSupport.zone(s);
		if (e.getBreakStartedAt() != null) {
			Instant breakEnd = e.getBreakStartedAt().isBefore(cutoff) ? cutoff : e.getBreakStartedAt().plusSeconds(60);
			ClockService.finishBreak(e, breakEnd, s);
		}
		e.setClockOut(cutoff.isAfter(e.getClockIn()) ? cutoff : e.getClockIn().plusSeconds(60));
		e.setAutoClosed(true);
		e.setNote(ClockService.appendNote(e.getNote(), "Clocked out automatically after " + hoursText(limitHours) + " hours"));
		entries.save(e);
		String span = TimeText.span(e.getClockIn(), e.getClockOut(), zone);
		audit.recordSystem(e, "UPDATED", "Clocked out automatically after " + hoursText(limitHours) + " hours (" + span + ")",
				"No clock-out was recorded");
		String name = support.name(e.getUserId());
		alerts.notify(e.getOrganizationId(), e.getUserId(), new AlertService.Alert("AUTO_CLOCK_OUT",
				"You were clocked out automatically", "Your shift that started " + TimeText.at(e.getClockIn(), zone)
						+ " had no clock-out, so it was closed after " + hoursText(limitHours) + " hours. Please fix the real end time.",
				"/app/timeclock/timesheet"));
		alerts.notifyManagers(e.getOrganizationId(), e.getUserId(), new AlertService.Alert("AUTO_CLOCK_OUT",
				name + " was clocked out automatically", "Shift " + span + " had no clock-out. Check the end time before approving.",
				"/app/timeclock/approvals"));
		return true;
	}

	private static String hoursText(BigDecimal h) {
		return h.stripTrailingZeros().toPlainString();
	}

	/* ── Not clocked in for a scheduled shift ───────────────────────── */

	public void alertLate(Instant now) {
		// Shifts that started in the last 3 hours
		List<ScheduleShift> started = schedule.startedBetween(now.minus(3, ChronoUnit.HOURS), now);
		for (ScheduleShift sh : started) {
			try {
				tx.executeWithoutResult(st -> alertIfNotIn(sh, now));
			} catch (RuntimeException ex) {
				JobRun.problem(sh.getOrganizationId(), ex);
				log.warn("Late check failed for scheduled shift {}: {}", sh.getId(), ex.getMessage());
			}
		}
	}

	private void alertIfNotIn(ScheduleShift sh, Instant now) {
		UUID org = sh.getOrganizationId();
		if (!support.moduleOn(org)) {
			return;
		}
		TcSettings s = support.settings(org);
		if (now.isBefore(sh.getStartsAt().plus(s.getLateGraceMinutes(), ChronoUnit.MINUTES)) || !now.isBefore(sh.getEndsAt())) {
			return;
		}
		ZoneId zone = TcSupport.zone(s);
		LocalDate day = sh.getStartsAt().atZone(zone).toLocalDate();
		if (!support.timeOff(org, sh.getUserId(), day, day).isEmpty()) {
			return; // approved time off that day
		}
		// Any punch from 4 hours before the shift on counts as being in.
		boolean in = !entries.overlapping(org, sh.getUserId(), sh.getStartsAt().minus(4, ChronoUnit.HOURS), now).isEmpty();
		if (in) {
			return;
		}
		String name = support.name(sh.getUserId());
		String when = TimeText.time(sh.getStartsAt(), zone);
		String ref = "late:" + sh.getId();
		alerts.notify(org, sh.getUserId(), new AlertService.Alert("LATE", "You haven't clocked in",
				"Your shift started at " + when + ". Clock in now, or tell your manager if you're not coming in.", "/app/timeclock", ref));
		alerts.notifyManagers(org, sh.getUserId(), new AlertService.Alert("LATE", name + " hasn't clocked in",
				name + "'s shift started at " + when + " and they haven't clocked in.", "/app/timeclock/team", ref));
	}
}
