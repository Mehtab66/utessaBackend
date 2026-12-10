package com.crm.crm_backend.timeclock.application;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.PayrollIdRequest;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.PayrollRulesRequest;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.PayrollRulesView;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.PeriodView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.PayrollRow;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.PayrollView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.TeamPeriodRow;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.TeamPeriodView;
import com.crm.crm_backend.timeclock.domain.PayPeriod;
import com.crm.crm_backend.timeclock.domain.PayrollId;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.domain.Timesheet;
import com.crm.crm_backend.timeclock.infrastructure.PayPeriodRepository;
import com.crm.crm_backend.timeclock.infrastructure.PayrollIdRepository;
import com.crm.crm_backend.timeclock.infrastructure.TcSettingsRepository;

/**
 * Closing a pay period: every timesheet approved, nobody still clocked in, no time fix waiting. A
 * closed period is locked (no edits, no reopening timesheets) and keeps the totals sent to payroll.
 * Also the payroll rules and the employee IDs used in provider exports.
 */
@Service
public class PayPeriodService {

	private final PayPeriodRepository periods;
	private final PayrollIdRepository payrollIds;
	private final TcSettingsRepository settingsRepo;
	private final TcSupport support;
	private final TimesheetService timesheets;
	private final PayrollService payroll;
	private final AlertService alerts;

	public PayPeriodService(PayPeriodRepository periods, PayrollIdRepository payrollIds, TcSettingsRepository settingsRepo,
			TcSupport support, TimesheetService timesheets, PayrollService payroll, AlertService alerts) {
		this.periods = periods;
		this.payrollIds = payrollIds;
		this.settingsRepo = settingsRepo;
		this.support = support;
		this.timesheets = timesheets;
		this.payroll = payroll;
		this.alerts = alerts;
	}

	/* ── Close and reopen ───────────────────────────────────────────── */

	@Transactional
	public PeriodView close(UserPrincipal p, LocalDate periodStart) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		TcSettings s = support.settings(org);
		TimeCalc.Period period = TcSupport.period(s, periodStart == null ? LocalDate.now(TcSupport.zone(s)) : periodStart);
		List<String> blockers = blockers(p, org, period);
		if (!blockers.isEmpty()) {
			throw ApiException.conflict("This pay period can't be closed yet: " + String.join("; ", blockers) + ".");
		}
		return view(save(org, period, p.userId(), support.name(p.userId()), false, payroll.report(org, period.start(), period.end())));
	}

	@Transactional
	public void reopen(UserPrincipal p, LocalDate periodStart) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		PayPeriod pp = periods.findByOrganizationIdAndPeriodStart(org, periodStart)
				.orElseThrow(() -> ApiException.notFound("That pay period isn't closed."));
		periods.delete(pp);
		alerts.notifyManagers(org, p.userId(), new AlertService.Alert("PERIOD_REOPENED", "A pay period was reopened",
				support.name(p.userId()) + " reopened " + TimeText.range(pp.getPeriodStart(), pp.getPeriodEnd())
						+ ". If payroll was already run, send the corrected file again.",
				"/app/timeclock/payroll?from=" + pp.getPeriodStart()));
	}

	/**
	 * Closes the period on its own once nothing is left to do (and tells managers payroll is ready).
	 * Returns true when it closed it.
	 */
	@Transactional
	public boolean closeIfReady(UUID org, TimeCalc.Period period) {
		TcSettings s = support.settings(org);
		if (!s.isAutoClosePeriods() || support.periodClosed(org, period.start())) {
			return false;
		}
		if (!blockers(null, org, period).isEmpty()) {
			return false;
		}
		PayrollView v = payroll.report(org, period.start(), period.end());
		if (v.rows().isEmpty()) {
			return false; // nobody worked: nothing to close
		}
		PayPeriod pp = save(org, period, null, FixService.SYSTEM, true, v);
		String gross = pp.getGrossPay() == null ? "" : " Gross pay: $" + pp.getGrossPay().toPlainString() + ".";
		alerts.notifyManagers(org, null, new AlertService.Alert("PAYROLL_READY", "Payroll is ready",
				"Every timesheet for " + TimeText.range(period.start(), period.end()) + " is approved, so the period was closed."
						+ gross + " Download the payroll file for your provider.",
				"/app/timeclock/payroll?from=" + period.start(), "PAYROLL_READY:" + period.start()));
		return true;
	}

	/** Why the period can't close yet (empty = it can). */
	private List<String> blockers(UserPrincipal p, UUID org, TimeCalc.Period period) {
		TcSettings s = support.settings(org);
		ZoneId zone = TcSupport.zone(s);
		java.util.ArrayList<String> out = new java.util.ArrayList<>();
		if (!period.end().isBefore(LocalDate.now(zone))) {
			out.add("it hasn't ended");
			return out;
		}
		if (support.periodClosed(org, period.start())) {
			out.add("it is already closed");
			return out;
		}
		TeamPeriodView team = timesheets.teamFor(org, period);
		int notApproved = 0;
		int clockedIn = 0;
		int fixes = 0;
		for (TeamPeriodRow r : team.rows()) {
			boolean hasTime = r.shifts() > 0 || r.totals().ptoMinutes() > 0;
			if (hasTime && !Timesheet.APPROVED.equals(r.status())) {
				notApproved++;
			}
			clockedIn += r.hasOpenEntry() ? 1 : 0;
			fixes += r.pendingFixes();
		}
		if (notApproved > 0) {
			out.add(notApproved + (notApproved == 1 ? " timesheet isn't" : " timesheets aren't") + " approved");
		}
		if (clockedIn > 0) {
			out.add(clockedIn + (clockedIn == 1 ? " person is" : " people are") + " still clocked in");
		}
		if (fixes > 0) {
			out.add(fixes + (fixes == 1 ? " time fix is" : " time fixes are") + " waiting");
		}
		return out;
	}

	private PayPeriod save(UUID org, TimeCalc.Period period, UUID by, String byName, boolean auto, PayrollView v) {
		PayPeriod pp = new PayPeriod();
		pp.setOrganizationId(org);
		pp.setPeriodStart(period.start());
		pp.setPeriodEnd(period.end());
		pp.setClosedAt(Instant.now());
		pp.setClosedBy(by);
		pp.setClosedByName(byName);
		pp.setAutoClosed(auto);
		pp.setPeople(v.rows().size());
		pp.setRegularMinutes(v.totals().regularMinutes());
		pp.setOvertimeMinutes(v.totals().overtimeMinutes());
		pp.setDoubleMinutes(v.totals().doubleTimeMinutes());
		pp.setPtoMinutes(v.totals().ptoMinutes());
		pp.setGrossPay(v.rows().stream().allMatch(PayrollRow::missingRate) && !v.rows().isEmpty() ? null : v.grossPay());
		return periods.saveAndFlush(pp);
	}

	/** Marks a closed period as sent to payroll (when its file is downloaded). */
	@Transactional
	public void markExported(UUID org, LocalDate periodStart) {
		periods.findByOrganizationIdAndPeriodStart(org, periodStart).ifPresent(pp -> {
			if (pp.getExportedAt() == null) {
				pp.setExportedAt(Instant.now());
				periods.save(pp);
			}
		});
	}

	public static PeriodView view(PayPeriod p) {
		return new PeriodView(p.getId(), p.getPeriodStart(), p.getPeriodEnd(), p.getClosedAt(), p.getClosedByName(), p.isAutoClosed(),
				p.getPeople(), p.getRegularMinutes(), p.getOvertimeMinutes(), p.getDoubleMinutes(), p.getPtoMinutes(), p.getGrossPay(),
				p.getExportedAt());
	}

	/* ── Employee IDs for the payroll provider ──────────────────────── */

	@Transactional
	public void setPayrollId(UserPrincipal p, UUID userId, PayrollIdRequest req) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		support.member(org, userId);
		String id = req == null ? null : TcSupport.clean(req.payrollId(), 50);
		PayrollId row = payrollIds.findByOrganizationIdAndUserId(org, userId).orElse(null);
		if (id == null) {
			if (row != null) {
				payrollIds.delete(row);
			}
			return;
		}
		if (row == null) {
			row = new PayrollId();
			row.setOrganizationId(org);
			row.setUserId(userId);
		}
		row.setPayrollId(id);
		payrollIds.save(row);
	}

	/* ── Rules ──────────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public PayrollRulesView rules(UserPrincipal p) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		return rulesView(org, support.settings(org));
	}

	@Transactional
	public PayrollRulesView saveRules(UserPrincipal p, PayrollRulesRequest r) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		TcSettings s = support.settings(org);
		if (r.autoSubmitTimesheets() != null) {
			s.setAutoSubmitTimesheets(r.autoSubmitTimesheets());
		}
		if (r.autoApproveTimesheets() != null) {
			s.setAutoApproveTimesheets(r.autoApproveTimesheets());
		}
		if (r.timesheetGraceHours() != null) {
			if (r.timesheetGraceHours() < 0 || r.timesheetGraceHours() > 168) {
				throw ApiException.badRequest("The wait after a pay period must be 0 to 168 hours.");
			}
			s.setTimesheetGraceHours(r.timesheetGraceHours());
		}
		if (r.autoApplyFixes() != null) {
			s.setAutoApplyFixes(r.autoApplyFixes());
		}
		BigDecimal dt = positive(r.dailyDtHours());
		if (dt != null && (dt.compareTo(BigDecimal.ONE) < 0 || dt.compareTo(BigDecimal.valueOf(24)) > 0)) {
			throw ApiException.badRequest("Double time must start between 1 and 24 hours a day.");
		}
		if (dt != null && s.getDailyOtHours() != null && dt.compareTo(s.getDailyOtHours()) <= 0) {
			throw ApiException.badRequest("Double time has to start after daily overtime (" + s.getDailyOtHours().stripTrailingZeros()
					.toPlainString() + " hours).");
		}
		s.setDailyDtHours(dt);
		if (r.dtMultiplier() != null) {
			if (r.dtMultiplier().compareTo(BigDecimal.ONE) < 0 || r.dtMultiplier().compareTo(BigDecimal.valueOf(5)) > 0) {
				throw ApiException.badRequest("The double time rate must be 1 to 5 times pay.");
			}
			s.setDtMultiplier(r.dtMultiplier());
		}
		BigDecimal warn = positive(r.otWarningHours());
		if (warn != null && warn.compareTo(BigDecimal.valueOf(40)) > 0) {
			throw ApiException.badRequest("Warn at most 40 hours before overtime.");
		}
		s.setOtWarningHours(warn);
		if (r.weeklySummary() != null) {
			s.setWeeklySummary(r.weeklySummary());
		}
		if (r.autoClosePeriods() != null) {
			s.setAutoClosePeriods(r.autoClosePeriods());
		}
		if (r.payrollFormat() != null) {
			String f = r.payrollFormat().trim().toUpperCase();
			if (!PayrollService.FORMATS.contains(f)) {
				throw ApiException.badRequest("Choose a payroll provider from the list.");
			}
			s.setPayrollFormat(f);
		}
		settingsRepo.save(s);
		return rulesView(org, s);
	}

	private PayrollRulesView rulesView(UUID org, TcSettings s) {
		return new PayrollRulesView(s.isAutoSubmitTimesheets(), s.isAutoApproveTimesheets(), s.getTimesheetGraceHours(),
				s.isAutoApplyFixes(), s.getDailyOtHours(), s.getWeeklyOtHours(), s.getOtMultiplier(), s.getDailyDtHours(),
				s.getDtMultiplier(), s.getOtWarningHours(), s.isWeeklySummary(), s.isAutoClosePeriods(), s.getPayrollFormat(),
				periods.findTop12ByOrganizationIdOrderByPeriodStartDesc(org).stream().map(PayPeriodService::view).toList());
	}

	private static BigDecimal positive(BigDecimal v) {
		return v == null || v.signum() <= 0 ? null : v;
	}
}
