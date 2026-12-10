package com.crm.crm_backend.timeclock.application;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.Member;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.BlackoutRequest;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.BlackoutView;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.CalendarItem;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.CalendarView;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.RulesRequest;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.RulesView;
import com.crm.crm_backend.timeclock.domain.Blackout;
import com.crm.crm_backend.timeclock.domain.PtoRequest;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.infrastructure.BlackoutRepository;
import com.crm.crm_backend.timeclock.infrastructure.PtoRequestRepository;
import com.crm.crm_backend.timeclock.infrastructure.TcSettingsRepository;

/**
 * Time off rules (notice, blackout dates, most people off per day, auto-approve, clearing shifts) and the
 * team time off calendar. Managers of time (tcadmin) set the rules, so HR can run time off without an admin.
 */
@Service
public class TimeOffService {

	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("MMM d");
	private static final int MAX_CALENDAR_DAYS = 62;

	/** Types the notice and blackout rules apply to (sick time and bereavement can't be planned). */
	static final Set<String> PLANNED = Set.of("VACATION", "PERSONAL");

	private final TcSupport support;
	private final TcSettingsRepository settingsRepo;
	private final BlackoutRepository blackouts;
	private final PtoRequestRepository requests;

	public TimeOffService(TcSupport support, TcSettingsRepository settingsRepo, BlackoutRepository blackouts, PtoRequestRepository requests) {
		this.support = support;
		this.settingsRepo = settingsRepo;
		this.blackouts = blackouts;
		this.requests = requests;
	}

	/* ── Rules ──────────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public RulesView rules(UserPrincipal p) {
		support.requireUseOrAdmin(p);
		UUID org = support.org(p);
		return view(p, org, support.settings(org));
	}

	@Transactional
	public RulesView updateRules(UserPrincipal p, RulesRequest req) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		TcSettings s = support.settings(org);
		if (req.autoApprove() != null) {
			s.setAutoApprovePto(req.autoApprove());
		}
		if (req.maxOffPerDay() != null) {
			if (req.maxOffPerDay() > 500) {
				throw ApiException.badRequest("The most people off per day must be 1 to 500 (or blank for no limit).");
			}
			s.setMaxOffPerDay(req.maxOffPerDay() <= 0 ? null : req.maxOffPerDay());
		}
		if (req.minNoticeDays() != null) {
			if (req.minNoticeDays() > 365) {
				throw ApiException.badRequest("Notice must be 0 to 365 days.");
			}
			s.setMinNoticeDays(req.minNoticeDays() <= 0 ? null : req.minNoticeDays());
		}
		if (req.removeShifts() != null) {
			s.setRemoveShiftsOnTimeOff(req.removeShifts());
		}
		if (req.trackBalances() != null) {
			s.setTrackBalances(req.trackBalances());
		}
		if (s.getPeriodAnchor() == null) {
			s.setPeriodAnchor(TimeCalc.startOfWeek(LocalDate.now(TcSupport.zone(s)), java.time.DayOfWeek.valueOf(s.getWeekStart())));
		}
		settingsRepo.save(s);
		return view(p, org, s);
	}

	private RulesView view(UserPrincipal p, UUID org, TcSettings s) {
		return new RulesView(s.isAutoApprovePto(), s.getMaxOffPerDay(), s.getMinNoticeDays(), s.isRemoveShiftsOnTimeOff(),
				s.isTrackBalances(), blackouts.findByOrganizationIdOrderByStartDateAsc(org).stream().map(TimeOffService::view).toList(),
				support.isAdmin(p));
	}

	/* ── Blackout dates ─────────────────────────────────────────────── */

	@Transactional
	public BlackoutView createBlackout(UserPrincipal p, BlackoutRequest req) {
		support.requireAdmin(p);
		Blackout b = new Blackout();
		b.setOrganizationId(support.org(p));
		apply(b, req);
		blackouts.save(b);
		return view(b);
	}

	@Transactional
	public BlackoutView updateBlackout(UserPrincipal p, UUID id, BlackoutRequest req) {
		support.requireAdmin(p);
		Blackout b = loadBlackout(support.org(p), id);
		apply(b, req);
		blackouts.save(b);
		return view(b);
	}

	@Transactional
	public void deleteBlackout(UserPrincipal p, UUID id) {
		support.requireAdmin(p);
		blackouts.delete(loadBlackout(support.org(p), id));
	}

	private static void apply(Blackout b, BlackoutRequest req) {
		String name = TcSupport.clean(req.name(), 120);
		if (name == null) {
			throw ApiException.badRequest("Give the blackout dates a name, for example \"Year-end audit\".");
		}
		if (req.startDate() == null || req.endDate() == null) {
			throw ApiException.badRequest("Choose the first and last day.");
		}
		if (req.endDate().isBefore(req.startDate())) {
			throw ApiException.badRequest("The last day can't be before the first day.");
		}
		if (ChronoUnit.DAYS.between(req.startDate(), req.endDate()) > 92) {
			throw ApiException.badRequest("Blackout dates can cover at most 3 months.");
		}
		b.setName(name);
		b.setStartDate(req.startDate());
		b.setEndDate(req.endDate());
	}

	private Blackout loadBlackout(UUID org, UUID id) {
		return blackouts.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Blackout dates not found."));
	}

	static BlackoutView view(Blackout b) {
		return new BlackoutView(b.getId(), b.getStartDate(), b.getEndDate(), b.getName());
	}

	/* ── Checks used when someone asks for time off ─────────────────── */

	/** Refuses vacation or personal time off that is too soon or falls on blackout dates. */
	public void requireAllowed(UUID org, String type, LocalDate start, LocalDate end, LocalDate today) {
		if (!PLANNED.contains(type)) {
			return;
		}
		TcSettings s = support.settings(org);
		if (s.getMinNoticeDays() != null && start.isBefore(today.plusDays(s.getMinNoticeDays()))) {
			throw ApiException.conflict(TcSupport.label(type) + " needs at least " + s.getMinNoticeDays() + " days' notice. The earliest first day is "
					+ today.plusDays(s.getMinNoticeDays()).format(DAY) + ".");
		}
		for (Blackout b : blackouts.findByOrganizationIdOrderByStartDateAsc(org)) {
			if (!b.getEndDate().isBefore(start) && !b.getStartDate().isAfter(end)) {
				throw ApiException.conflict(range(b.getStartDate(), b.getEndDate()) + " are blackout dates (" + b.getName()
						+ "). Vacation and personal time off can't be booked then.");
			}
		}
	}

	/**
	 * Days in [start, end] when the practice's limit of people off is already reached by others
	 * (approved time off). Empty when there is no limit.
	 */
	public List<String> busyDays(UUID org, UUID user, LocalDate start, LocalDate end, UUID except) {
		TcSettings s = support.settings(org);
		Integer max = s.getMaxOffPerDay();
		if (max == null) {
			return List.of();
		}
		Map<LocalDate, Set<UUID>> off = offByDay(org, start, end, user, except);
		List<String> out = new ArrayList<>();
		for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
			int n = off.getOrDefault(d, Set.of()).size();
			if (n >= max) {
				out.add(d.format(DAY) + ": " + n + (n == 1 ? " person" : " people") + " already off (limit " + max + ")");
			}
		}
		return out;
	}

	/** People with approved time off each day in [from, to], leaving out {@code skipUser} and request {@code except}. */
	private Map<LocalDate, Set<UUID>> offByDay(UUID org, LocalDate from, LocalDate to, UUID skipUser, UUID except) {
		Map<LocalDate, Set<UUID>> off = new TreeMap<>();
		for (PtoRequest r : requests.findByOrganizationIdOrderByStartDateDesc(org)) {
			if (!PtoRequest.APPROVED.equals(r.getStatus()) || r.getEndDate().isBefore(from) || r.getStartDate().isAfter(to)
					|| r.getUserId().equals(skipUser) || r.getId().equals(except)) {
				continue;
			}
			for (LocalDate d = max(r.getStartDate(), from); !d.isAfter(min(r.getEndDate(), to)); d = d.plusDays(1)) {
				off.computeIfAbsent(d, k -> new HashSet<>()).add(r.getUserId());
			}
		}
		return off;
	}

	/* ── Calendar ───────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public CalendarView calendar(UserPrincipal p, LocalDate fromParam, LocalDate toParam) {
		support.requireUseOrAdmin(p);
		UUID org = support.org(p);
		TcSettings s = support.settings(org);
		LocalDate today = LocalDate.now(TcSupport.zone(s));
		LocalDate from = fromParam == null ? today.withDayOfMonth(1) : fromParam;
		LocalDate to = toParam == null ? from.plusMonths(1).minusDays(1) : toParam;
		if (to.isBefore(from) || ChronoUnit.DAYS.between(from, to) + 1 > MAX_CALENDAR_DAYS) {
			throw ApiException.badRequest("Choose a range of " + MAX_CALENDAR_DAYS + " days or less.");
		}
		boolean team = support.isAdmin(p);
		Map<UUID, Member> members = team ? support.allMembers(org) : Map.of();
		List<CalendarItem> items = new ArrayList<>();
		for (PtoRequest r : requests.findByOrganizationIdOrderByStartDateDesc(org)) {
			boolean live = PtoRequest.APPROVED.equals(r.getStatus()) || PtoRequest.PENDING.equals(r.getStatus());
			if (!live || r.getEndDate().isBefore(from) || r.getStartDate().isAfter(to)) {
				continue;
			}
			if (!team && !r.getUserId().equals(p.userId())) {
				continue;
			}
			Member m = members.get(r.getUserId());
			items.add(new CalendarItem(r.getId(), r.getUserId(), m != null ? m.name() : support.name(r.getUserId()), r.getPtoType(),
					r.getStatus(), r.getStartDate(), r.getEndDate(), r.getHours()));
		}
		Map<LocalDate, Integer> counts = new TreeMap<>();
		offByDay(org, from, to, null, null).forEach((d, users) -> counts.put(d, users.size()));
		return new CalendarView(from, to, s.getMaxOffPerDay(),
				support.holidays(org, from, to).stream().map(HolidayService::view).toList(),
				blackouts.findByOrganizationIdOrderByStartDateAsc(org).stream()
						.filter(b -> !b.getEndDate().isBefore(from) && !b.getStartDate().isAfter(to)).map(TimeOffService::view).toList(),
				items, counts, team);
	}

	static String range(LocalDate a, LocalDate b) {
		return a.equals(b) ? a.format(DAY) : a.format(DAY) + " to " + b.format(DAY);
	}

	private static LocalDate max(LocalDate a, LocalDate b) {
		return a.isAfter(b) ? a : b;
	}

	private static LocalDate min(LocalDate a, LocalDate b) {
		return a.isBefore(b) ? a : b;
	}
}
