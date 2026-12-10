package com.crm.crm_backend.timeclock.application;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.Member;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.SettingsRequest;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.SettingsView;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.infrastructure.TcSettingsRepository;

/** Pay period, overtime and rounding rules. Everyone can read them; owners and admins change them. */
@Service
public class TcSettingsService {

	private static final List<String> PERIODS = List.of("WEEKLY", "BIWEEKLY", "SEMI_MONTHLY");
	private static final List<Integer> ROUNDING = List.of(0, 5, 6, 10, 15);

	private final TcSettingsRepository repo;
	private final TcSupport support;

	public TcSettingsService(TcSettingsRepository repo, TcSupport support) {
		this.repo = repo;
		this.support = support;
	}

	@Transactional(readOnly = true)
	public SettingsView get(UserPrincipal p) {
		support.requireUseOrAdmin(p);
		return view(p, support.settings(support.org(p)));
	}

	@Transactional
	public SettingsView update(UserPrincipal p, SettingsRequest req) {
		RoleGuard.requireOrgAccess(p, TcSupport.SETTINGS);
		UUID org = support.org(p);
		TcSettings s = support.settings(org);

		if (req.timezone() != null) {
			try {
				s.setTimezone(ZoneId.of(req.timezone().trim()).getId());
			} catch (Exception e) {
				throw ApiException.badRequest("That time zone isn't recognised.");
			}
		}
		if (req.payPeriod() != null) {
			String pp = req.payPeriod().trim().toUpperCase();
			if (!PERIODS.contains(pp)) {
				throw ApiException.badRequest("Pay period must be weekly, every two weeks or twice a month.");
			}
			s.setPayPeriod(pp);
		}
		if (req.weekStart() != null) {
			try {
				s.setWeekStart(DayOfWeek.valueOf(req.weekStart().trim().toUpperCase()).name());
			} catch (IllegalArgumentException e) {
				throw ApiException.badRequest("The workweek must start on a day of the week.");
			}
		}
		if (req.dailyOtHours() != null) {
			s.setDailyOtHours(hours(req.dailyOtHours(), 24, "Daily overtime"));
		}
		if (req.weeklyOtHours() != null) {
			s.setWeeklyOtHours(hours(req.weeklyOtHours(), 168, "Weekly overtime"));
		}
		if (req.roundingMinutes() != null) {
			if (!ROUNDING.contains(req.roundingMinutes())) {
				throw ApiException.badRequest("Rounding must be none, 5, 6, 10 or 15 minutes.");
			}
			s.setRoundingMinutes(req.roundingMinutes());
		}
		if (req.allowManualEntries() != null) {
			s.setAllowManualEntries(req.allowManualEntries());
		}
		// Breaks
		if (req.restBreakMinutes() != null) {
			s.setRestBreakMinutes(between(req.restBreakMinutes(), 1, 60, "A rest break must be 1 to 60 minutes."));
		}
		if (req.restBreakPaid() != null) {
			s.setRestBreakPaid(req.restBreakPaid());
		}
		if (req.mealBreakMinutes() != null) {
			s.setMealBreakMinutes(between(req.mealBreakMinutes(), 5, 120, "A meal break must be 5 to 120 minutes."));
		}
		if (req.mealBreakAfterHours() != null) {
			s.setMealBreakAfterHours(hours(req.mealBreakAfterHours(), 16, "The meal break question"));
		}
		// Forgotten clock-outs and lateness
		if (req.autoClockOutHours() != null) {
			BigDecimal h = hours(req.autoClockOutHours(), 24, "Automatic clock-out");
			if (h != null && h.compareTo(BigDecimal.valueOf(4)) < 0) {
				throw ApiException.badRequest("Automatic clock-out must be at least 4 hours (or 0 for never).");
			}
			s.setAutoClockOutHours(h);
		}
		if (req.lateGraceMinutes() != null) {
			s.setLateGraceMinutes(between(req.lateGraceMinutes(), 0, 60, "The late grace period must be 0 to 60 minutes."));
		}
		if (req.earlyClockInMinutes() != null) {
			// Negative = no limit
			s.setEarlyClockInMinutes(req.earlyClockInMinutes() < 0 ? null
					: between(req.earlyClockInMinutes(), 0, 240, "Early clock-in must be 0 to 240 minutes."));
		}
		// Pay
		if (req.otMultiplier() != null) {
			if (req.otMultiplier().compareTo(BigDecimal.ONE) < 0 || req.otMultiplier().compareTo(BigDecimal.valueOf(3)) > 0) {
				throw ApiException.badRequest("The overtime rate must be between 1x and 3x.");
			}
			s.setOtMultiplier(req.otMultiplier().setScale(2, java.math.RoundingMode.HALF_UP));
		}
		// Balances
		if (req.trackBalances() != null) {
			s.setTrackBalances(req.trackBalances());
		}
		if (req.ptoAccrualPerHours() != null) {
			s.setPtoAccrualPerHours(hours(req.ptoAccrualPerHours(), 2000, "PTO accrual"));
		}
		if (req.ptoCapHours() != null) {
			s.setPtoCapHours(hours(req.ptoCapHours(), 2000, "The PTO cap"));
		}
		if (req.sickAccrualPerHours() != null) {
			s.setSickAccrualPerHours(hours(req.sickAccrualPerHours(), 2000, "Sick time accrual"));
		}
		if (req.sickCapHours() != null) {
			s.setSickCapHours(hours(req.sickCapHours(), 2000, "The sick time cap"));
		}
		if (req.ownerTracksTime() != null) {
			s.setOwnerTracksTime(req.ownerTracksTime());
		}
		if (req.emailAlerts() != null) {
			s.setEmailAlerts(req.emailAlerts());
		}
		// Weekly and biweekly periods start on the first day of the workweek.
		LocalDate anchor = req.periodAnchor() != null ? req.periodAnchor() : s.getPeriodAnchor();
		if (anchor == null) {
			anchor = LocalDate.now(TcSupport.zone(s));
		}
		s.setPeriodAnchor(TimeCalc.startOfWeek(anchor, DayOfWeek.valueOf(s.getWeekStart())));
		repo.save(s);
		return view(p, s);
	}

	private static int between(int v, int min, int max, String message) {
		if (v < min || v > max) {
			throw ApiException.badRequest(message);
		}
		return v;
	}

	/** Zero (or less) clears the limit; otherwise 1 … max hours. */
	private static BigDecimal hours(BigDecimal v, int max, String label) {
		if (v.signum() <= 0) {
			return null;
		}
		if (v.compareTo(BigDecimal.ONE) < 0 || v.compareTo(BigDecimal.valueOf(max)) > 0) {
			throw ApiException.badRequest(label + " must be between 1 and " + max + " hours (or 0 for none).");
		}
		return v.setScale(2, java.math.RoundingMode.HALF_UP);
	}

	private SettingsView view(UserPrincipal p, TcSettings s) {
		TimeCalc.Period current = TcSupport.period(s, LocalDate.now(TcSupport.zone(s)));
		return new SettingsView(s.getTimezone(), s.getPayPeriod(), s.getPeriodAnchor(), s.getWeekStart(), s.getDailyOtHours(),
				s.getWeeklyOtHours(), s.getRoundingMinutes(), s.isAllowManualEntries(), support.canEditSettings(p),
				support.isAdmin(p), current.start(), current.end(), s.getRestBreakMinutes(), s.isRestBreakPaid(),
				s.getMealBreakMinutes(), s.getMealBreakAfterHours(), s.getAutoClockOutHours(), s.getOtMultiplier(),
				s.getLateGraceMinutes(), s.getEarlyClockInMinutes(), s.isTrackBalances(), s.getPtoAccrualPerHours(),
				s.getPtoCapHours(), s.getSickAccrualPerHours(), s.getSickCapHours(), s.isEmailAlerts(),
				s.isOwnerTracksTime(), !"OWNER".equalsIgnoreCase(p.role()) || s.isOwnerTracksTime());
	}

	@Transactional(readOnly = true)
	public List<Member> members(UserPrincipal p) {
		support.requireAdmin(p);
		return List.copyOf(support.members(support.org(p)).values());
	}
}
