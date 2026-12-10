package com.crm.crm_backend.timeclock.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.Member;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.PayrollRow;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.PayrollView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.Totals;
import com.crm.crm_backend.timeclock.domain.PayRate;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.domain.TimeEntry;
import com.crm.crm_backend.timeclock.domain.Timesheet;
import com.crm.crm_backend.timeclock.infrastructure.TimesheetRepository;
import com.crm.crm_backend.timeclock.infrastructure.PayPeriodRepository;
import com.crm.crm_backend.timeclock.infrastructure.PayrollIdRepository;
import com.crm.crm_backend.timeclock.domain.PayrollId;

/**
 * Hours and gross pay per person for a date range (default: the current pay period), and the CSV for
 * payroll. Pay for each day uses the rate in effect that day: regular hours x rate, overtime hours x
 * rate x the overtime multiplier, paid time off hours x rate.
 */
@Service
public class PayrollService {

	private static final int MAX_DAYS = 62;
	private static final BigDecimal SIXTY = BigDecimal.valueOf(60);

	private final TimesheetRepository timesheets;
	private final TcSupport support;
	private final TimesheetService sheetService;
	private final PayRateService rates;
	private final PolicyResolver policies;
	private final PayrollIdRepository payrollIds;
	private final PayPeriodRepository payPeriods;

	public PayrollService(TimesheetRepository timesheets, TcSupport support, TimesheetService sheetService, PayRateService rates,
			PolicyResolver policies, PayrollIdRepository payrollIds, PayPeriodRepository payPeriods) {
		this.payrollIds = payrollIds;
		this.payPeriods = payPeriods;
		this.policies = policies;
		this.timesheets = timesheets;
		this.support = support;
		this.sheetService = sheetService;
		this.rates = rates;
	}

	@Transactional(readOnly = true)
	public PayrollView report(UserPrincipal p, LocalDate fromParam, LocalDate toParam) {
		support.requireAdmin(p);
		return report(support.org(p), fromParam, toParam);
	}

	/** The report for a practice, with no access check (used by the automatic period close). */
	PayrollView report(UUID org, LocalDate fromParam, LocalDate toParam) {
		TcSettings s = support.settings(org);
		ZoneId zone = TcSupport.zone(s);
		TimeCalc.Period current = TcSupport.period(s, LocalDate.now(zone));
		// No end date: the whole pay period containing "from" (or the current one).
		TimeCalc.Period snapped = fromParam == null ? current : TcSupport.period(s, fromParam);
		LocalDate from = toParam == null ? snapped.start() : (fromParam == null ? current.start() : fromParam);
		LocalDate to = toParam == null ? snapped.end() : toParam;
		if (to.isBefore(from)) {
			throw ApiException.badRequest("The end date can't be before the start date.");
		}
		if (ChronoUnit.DAYS.between(from, to) + 1 > MAX_DAYS) {
			throw ApiException.badRequest("Choose a range of " + MAX_DAYS + " days or less.");
		}
		TimeCalc.Period range = new TimeCalc.Period(from, to);
		TimeCalc.Period exact = TcSupport.period(s, from);
		boolean isPeriod = exact.start().equals(from) && exact.end().equals(to);
		Instant now = Instant.now();

		TimesheetService.Bulk bulk = sheetService.bulk(org, s, range);
		Map<UUID, NavigableMap<LocalDate, PayRate>> rateLines = rates.timeline(org);
		Map<UUID, Timesheet> sheets = isPeriod
				? timesheets.findByOrganizationIdAndPeriodStart(org, from).stream()
						.collect(Collectors.toMap(Timesheet::getUserId, t -> t, (a, b) -> a))
				: Map.of();
		BigDecimal mult = s.getOtMultiplier() == null ? new BigDecimal("1.5") : s.getOtMultiplier();
		BigDecimal dtMult = s.getDtMultiplier() == null ? new BigDecimal("2") : s.getDtMultiplier();
		Map<UUID, String> ids = payrollIds.findByOrganizationId(org).stream()
				.collect(Collectors.toMap(PayrollId::getUserId, PayrollId::getPayrollId, (a, b) -> a));
		java.util.Set<LocalDate> holidayDays = support.holidays(org, from, to).stream()
				.map(com.crm.crm_backend.timeclock.domain.Holiday::getHolidayDate).collect(Collectors.toSet());
		Map<UUID, PolicyResolver.Resolved> resolved = holidayDays.isEmpty() ? Map.of() : policies.resolveAll(org);

		List<PayrollRow> rows = new ArrayList<>();
		Totals sum = Totals.ZERO;
		BigDecimal gross = BigDecimal.ZERO.setScale(2);
		int unapproved = 0;
		int missing = 0;
		for (Member m : support.members(org).values()) {
			TimesheetService.Detail d = sheetService.detail(s, m.userId(), m.name(), range, now, bulk);
			Totals t = d.totals();
			List<TimeEntry> inRange = bulk.entries().getOrDefault(m.userId(), List.of()).stream()
					.filter(e -> TimesheetService.inPeriod(e, range, zone)).toList();
			if (t.paidMinutes() == 0 && inRange.isEmpty()) {
				continue; // nobody to pay: skip people with no time at all
			}

			// Pay, day by day at that day's rate
			NavigableMap<LocalDate, PayRate> line = rateLines.get(m.userId());
			Map<LocalDate, TcSupport.DayOff> off = bulk.off().getOrDefault(m.userId(), Map.of());
			BigDecimal regPay = BigDecimal.ZERO;
			BigDecimal otPay = BigDecimal.ZERO;
			BigDecimal ptoPay = BigDecimal.ZERO;
			BigDecimal holPay = BigDecimal.ZERO;
			BigDecimal dtPay = BigDecimal.ZERO;
			long holMinutes = 0;
			PolicyResolver.Resolved pol = resolved.get(m.userId());
			BigDecimal holMult = pol == null || !pol.has() ? null : pol.policy().getHolidayWorkMultiplier();
			boolean noRate = false;
			for (TimeCalc.DayTotals day : d.days().values()) {
				TcSupport.DayOff o = off.get(day.date());
				long ptoMin = o == null ? 0 : o.minutes();
				long workPaid = day.regularMinutes() + day.overtimeMinutes() + day.doubleTimeMinutes();
				if (workPaid == 0 && ptoMin == 0) {
					continue;
				}
				long workedOnHoliday = holidayDays.contains(day.date()) ? workPaid : 0;
				holMinutes += workedOnHoliday;
				PayRate r = PayRateService.on(line, day.date());
				if (r == null) {
					noRate = true;
					continue;
				}
				BigDecimal perMin = r.getHourlyRate().divide(SIXTY, 10, RoundingMode.HALF_UP);
				regPay = regPay.add(perMin.multiply(BigDecimal.valueOf(day.regularMinutes())));
				otPay = otPay.add(perMin.multiply(mult).multiply(BigDecimal.valueOf(day.overtimeMinutes())));
				ptoPay = ptoPay.add(perMin.multiply(BigDecimal.valueOf(ptoMin)));
				dtPay = dtPay.add(perMin.multiply(dtMult).multiply(BigDecimal.valueOf(day.doubleTimeMinutes())));
				if (workedOnHoliday > 0 && holMult != null && holMult.compareTo(BigDecimal.ONE) > 0) {
					// Extra for working on a company holiday: the part above 1x
					holPay = holPay.add(perMin.multiply(holMult.subtract(BigDecimal.ONE)).multiply(BigDecimal.valueOf(workedOnHoliday)));
				}
			}
			PayRate last = PayRateService.on(line, to);
			boolean hasAnyRate = line != null && !line.isEmpty();
			BigDecimal rowGross = noRate ? null : money(regPay.add(otPay).add(ptoPay).add(holPay).add(dtPay));
			if (noRate) {
				missing++;
			} else {
				gross = gross.add(rowGross);
			}
			String status = isPeriod ? (sheets.get(m.userId()) == null ? Timesheet.OPEN : sheets.get(m.userId()).getStatus()) : null;
			if (status != null && !Timesheet.APPROVED.equals(status)) {
				unapproved++;
			}
			rows.add(new PayrollRow(m.userId(), m.name(), m.email(), m.role(), m.roleName(), t.regularMinutes(), t.overtimeMinutes(),
					t.ptoMinutes(), t.breakMinutes(), t.paidMinutes(), inRange.size(), inRange.stream().anyMatch(TimeEntry::isOpen),
					status, t.paidBreakMinutes(), last == null ? null : last.getHourlyRate(), last != null && last.isOtExempt(),
					hasAnyRate ? money(regPay) : null, hasAnyRate ? money(otPay) : null, hasAnyRate ? money(ptoPay) : null, rowGross,
					noRate, d.flags(), holMinutes, hasAnyRate ? money(holPay) : null, t.doubleTimeMinutes(),
					hasAnyRate ? money(dtPay) : null, ids.get(m.userId())));
			sum = sum.plus(t);
		}
		return new PayrollView(from, to, isPeriod, rows, sum, gross, mult, unapproved, missing, dtMult,
				isPeriod ? payPeriods.findByOrganizationIdAndPeriodStart(org, from).map(PayPeriodService::view).orElse(null) : null,
				s.getPayrollFormat());
	}

	private static BigDecimal money(BigDecimal v) {
		return v.setScale(2, RoundingMode.HALF_UP);
	}

	public static final List<String> FORMATS = List.of("GENERIC", "GUSTO", "ADP", "PAYCHEX", "QUICKBOOKS");

	@Transactional(readOnly = true)
	public String csv(UserPrincipal p, LocalDate from, LocalDate to) {
		return csv(p, from, to, null);
	}

	/**
	 * The payroll file. GENERIC has every column; the others are laid out the way those providers'
	 * hours imports usually expect (check the column names against your provider's template once).
	 */
	@Transactional(readOnly = true)
	public String csv(UserPrincipal p, LocalDate from, LocalDate to, String formatParam) {
		PayrollView v = report(p, from, to);
		String format = formatParam == null || formatParam.isBlank() ? v.format() : formatParam.trim().toUpperCase();
		if (!FORMATS.contains(format)) {
			throw ApiException.badRequest("Unknown payroll format.");
		}
		return switch (format) {
			case "GUSTO" -> gusto(v);
			case "ADP" -> adp(v);
			case "PAYCHEX" -> paychex(v);
			case "QUICKBOOKS" -> quickbooks(v);
			default -> generic(v);
		};
	}

	/** Same columns, in the same order, as before Phase 3; new columns are only added at the end. */
	private static String generic(PayrollView v) {
		StringBuilder sb = new StringBuilder();
		sb.append("Employee,Email,Role,Period start,Period end,Regular hours,Overtime hours,PTO hours,Total paid hours,")
				.append("Paid break hours,Unpaid break hours,Shifts,Hourly rate,Overtime exempt,Regular pay,Overtime pay,PTO pay,")
				.append("Holiday hours worked,Holiday premium pay,Gross pay,Timesheet status,Double time hours,Double time pay,Employee ID\n");
		for (PayrollRow r : v.rows()) {
			sb.append(cell(r.name())).append(',')
					.append(cell(r.email())).append(',')
					.append(cell(r.roleName())).append(',')
					.append(v.from()).append(',')
					.append(v.to()).append(',')
					.append(hours(r.regularMinutes())).append(',')
					.append(hours(r.overtimeMinutes())).append(',')
					.append(hours(r.ptoMinutes())).append(',')
					.append(hours(r.paidMinutes())).append(',')
					.append(hours(r.paidBreakMinutes())).append(',')
					.append(hours(r.breakMinutes())).append(',')
					.append(r.shifts()).append(',')
					.append(plain(r.hourlyRate())).append(',')
					.append(r.otExempt() ? "Yes" : "No").append(',')
					.append(plain(r.regularPay())).append(',')
					.append(plain(r.overtimePay())).append(',')
					.append(plain(r.ptoPay())).append(',')
					.append(hours(r.holidayWorkedMinutes())).append(',')
					.append(plain(r.holidayPay())).append(',')
					.append(r.missingRate() ? cell("No pay rate") : plain(r.grossPay())).append(',')
					.append(cell(r.timesheetStatus() == null ? "" : r.timesheetStatus())).append(',')
					.append(hours(r.doubleTimeMinutes())).append(',')
					.append(plain(r.doubleTimePay())).append(',')
					.append(cell(r.payrollId()))
					.append('\n');
		}
		return sb.toString();
	}

	private static String gusto(PayrollView v) {
		StringBuilder sb = new StringBuilder("Employee ID,First Name,Last Name,Email,Regular Hours,Overtime Hours,Double Overtime Hours,")
				.append("Paid Time Off Hours,Holiday Hours\n");
		for (PayrollRow r : v.rows()) {
			String[] n = split(r.name());
			sb.append(cell(r.payrollId())).append(',').append(cell(n[0])).append(',').append(cell(n[1])).append(',')
					.append(cell(r.email())).append(',').append(hours(r.regularMinutes())).append(',')
					.append(hours(r.overtimeMinutes())).append(',').append(hours(r.doubleTimeMinutes())).append(',')
					.append(hours(r.ptoMinutes())).append(',').append(hours(r.holidayWorkedMinutes())).append('\n');
		}
		return sb.toString();
	}

	/** ADP paydata import layout: File # is the employee's ADP file number. */
	private static String adp(PayrollView v) {
		StringBuilder sb = new StringBuilder("Co Code,Batch ID,File #,Employee Name,Reg Hours,O/T Hours,Hours 3 Code,Hours 3 Amount,")
				.append("Hours 4 Code,Hours 4 Amount\n");
		for (PayrollRow r : v.rows()) {
			sb.append(",,").append(cell(r.payrollId())).append(',').append(cell(r.name())).append(',')
					.append(hours(r.regularMinutes())).append(',').append(hours(r.overtimeMinutes())).append(',')
					.append(r.doubleTimeMinutes() > 0 ? "DBL" : "").append(',')
					.append(r.doubleTimeMinutes() > 0 ? hours(r.doubleTimeMinutes()) : "").append(',')
					.append(r.ptoMinutes() > 0 ? "VAC" : "").append(',')
					.append(r.ptoMinutes() > 0 ? hours(r.ptoMinutes()) : "").append('\n');
		}
		return sb.toString();
	}

	private static String paychex(PayrollView v) {
		StringBuilder sb = new StringBuilder("Employee ID,Last Name,First Name,Regular Hours,Overtime Hours,Double Time Hours,PTO Hours\n");
		for (PayrollRow r : v.rows()) {
			String[] n = split(r.name());
			sb.append(cell(r.payrollId())).append(',').append(cell(n[1])).append(',').append(cell(n[0])).append(',')
					.append(hours(r.regularMinutes())).append(',').append(hours(r.overtimeMinutes())).append(',')
					.append(hours(r.doubleTimeMinutes())).append(',').append(hours(r.ptoMinutes())).append('\n');
		}
		return sb.toString();
	}

	private static String quickbooks(PayrollView v) {
		StringBuilder sb = new StringBuilder("Employee,Regular Pay Hours,Overtime Pay Hours,Double Overtime Pay Hours,Paid Time Off Hours\n");
		for (PayrollRow r : v.rows()) {
			sb.append(cell(r.name())).append(',').append(hours(r.regularMinutes())).append(',')
					.append(hours(r.overtimeMinutes())).append(',').append(hours(r.doubleTimeMinutes())).append(',')
					.append(hours(r.ptoMinutes())).append('\n');
		}
		return sb.toString();
	}

	/** "Mary Ann Smith" → ["Mary Ann", "Smith"]. */
	static String[] split(String name) {
		String n = name == null ? "" : name.trim();
		int i = n.lastIndexOf(' ');
		return i < 0 ? new String[] { n, "" } : new String[] { n.substring(0, i), n.substring(i + 1) };
	}

	private static String plain(BigDecimal v) {
		return v == null ? "" : v.setScale(2, RoundingMode.HALF_UP).toPlainString();
	}

	static String hours(long minutes) {
		return BigDecimal.valueOf(minutes).divide(BigDecimal.valueOf(60), 2, RoundingMode.HALF_UP).toPlainString();
	}

	/** Quotes a CSV cell and defuses spreadsheet formulas (=, +, -, @ at the start). */
	static String cell(String v) {
		if (v == null) {
			return "";
		}
		String t = v;
		if (!t.isEmpty() && "=+-@".indexOf(t.charAt(0)) >= 0) {
			t = "'" + t;
		}
		return "\"" + t.replace("\"", "\"\"") + "\"";
	}
}
