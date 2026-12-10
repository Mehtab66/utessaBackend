package com.crm.crm_backend.timeclock.application;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.HolidayRequest;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.HolidayView;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.HolidaysView;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.PresetRequest;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.PresetView;
import com.crm.crm_backend.timeclock.domain.Holiday;
import com.crm.crm_backend.timeclock.infrastructure.HolidayRepository;

/**
 * Company holidays. Load the US holidays in one click; each one comes back next year by itself
 * (moved to the right date, e.g. Thanksgiving is the 4th Thursday). Paid hours come from each person's policy.
 */
@Service
public class HolidayService {

	private static final Logger log = LoggerFactory.getLogger(HolidayService.class);

	/** A holiday rule: key, name, and whether most practices close that day. */
	record Preset(String key, String name, boolean common) {
	}

	static final List<Preset> PRESETS = List.of(
			new Preset("FIXED_01_01", "New Year's Day", true),
			new Preset("US_MLK", "Martin Luther King Jr. Day", false),
			new Preset("US_PRESIDENTS", "Presidents' Day", false),
			new Preset("US_MEMORIAL", "Memorial Day", true),
			new Preset("FIXED_06_19", "Juneteenth", false),
			new Preset("FIXED_07_04", "Independence Day", true),
			new Preset("US_LABOR", "Labor Day", true),
			new Preset("US_COLUMBUS", "Columbus Day", false),
			new Preset("FIXED_11_11", "Veterans Day", false),
			new Preset("US_THANKSGIVING", "Thanksgiving Day", true),
			new Preset("US_DAY_AFTER_THANKSGIVING", "Day after Thanksgiving", false),
			new Preset("FIXED_12_24", "Christmas Eve", false),
			new Preset("FIXED_12_25", "Christmas Day", true));

	private final HolidayRepository repo;
	private final TcSupport support;

	public HolidayService(HolidayRepository repo, TcSupport support) {
		this.repo = repo;
		this.support = support;
	}

	/* ── Dates ──────────────────────────────────────────────────────── */

	/**
	 * The date a rule falls on in a year. FIXED_MM_DD: that day, moved to Friday / Monday when it falls on a
	 * weekend (the day offices close). DATE_MM_DD: that day exactly. US_*: the US federal rule.
	 */
	static LocalDate dateFor(String rule, int year) {
		if (rule == null) {
			return null;
		}
		try {
			if (rule.startsWith("FIXED_") || rule.startsWith("DATE_")) {
				String[] p = rule.split("_");
				LocalDate d = LocalDate.of(year, Integer.parseInt(p[1]), Math.min(Integer.parseInt(p[2]),
						LocalDate.of(year, Integer.parseInt(p[1]), 1).lengthOfMonth()));
				if (rule.startsWith("DATE_")) {
					return d;
				}
				return switch (d.getDayOfWeek()) {
					case SATURDAY -> d.minusDays(1);
					case SUNDAY -> d.plusDays(1);
					default -> d;
				};
			}
			return switch (rule) {
				case "US_MLK" -> nth(year, 1, DayOfWeek.MONDAY, 3);
				case "US_PRESIDENTS" -> nth(year, 2, DayOfWeek.MONDAY, 3);
				case "US_MEMORIAL" -> LocalDate.of(year, 5, 1).with(TemporalAdjusters.lastInMonth(DayOfWeek.MONDAY));
				case "US_LABOR" -> nth(year, 9, DayOfWeek.MONDAY, 1);
				case "US_COLUMBUS" -> nth(year, 10, DayOfWeek.MONDAY, 2);
				case "US_THANKSGIVING" -> nth(year, 11, DayOfWeek.THURSDAY, 4);
				case "US_DAY_AFTER_THANKSGIVING" -> nth(year, 11, DayOfWeek.THURSDAY, 4).plusDays(1);
				default -> null;
			};
		} catch (RuntimeException e) {
			return null;
		}
	}

	private static LocalDate nth(int year, int month, DayOfWeek dow, int n) {
		return LocalDate.of(year, month, 1).with(TemporalAdjusters.dayOfWeekInMonth(n, dow));
	}

	/** The year a holiday's rule belongs to (New Year's Day observed on Dec 31 belongs to the next year). */
	static int ruleYear(Holiday h) {
		int y = h.getHolidayDate().getYear();
		LocalDate next = dateFor(h.getRuleKey(), y + 1);
		return next != null && next.equals(h.getHolidayDate()) ? y + 1 : y;
	}

	/* ── Reading ────────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public HolidaysView list(UserPrincipal p, Integer yearParam) {
		support.requireUseOrAdmin(p);
		UUID org = support.org(p);
		int year = yearParam == null ? LocalDate.now(TcSupport.zone(support.settings(org))).getYear() : yearParam;
		if (year < 2000 || year > 2100) {
			throw ApiException.badRequest("Choose a year between 2000 and 2100.");
		}
		List<Holiday> all = repo.findByOrganizationIdAndHolidayDateBetweenOrderByHolidayDateAsc(org, LocalDate.of(year, 1, 1),
				LocalDate.of(year, 12, 31));
		List<PresetView> presets = new ArrayList<>();
		for (Preset pr : PRESETS) {
			LocalDate d = dateFor(pr.key(), year);
			boolean added = !repo.findRule(org, pr.key(), d.minusDays(3), d.plusDays(3)).isEmpty()
					|| repo.existsByOrganizationIdAndHolidayDate(org, d);
			presets.add(new PresetView(pr.key(), pr.name(), d, pr.common(), added));
		}
		return new HolidaysView(year, all.stream().map(HolidayService::view).toList(), presets, support.isAdmin(p));
	}

	/* ── Changing ───────────────────────────────────────────────────── */

	/** Adds the chosen US holidays for a year (skipping any already there). Returns how many were added. */
	@Transactional
	public int addPresets(UserPrincipal p, PresetRequest req) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		int year = req.year() == null ? LocalDate.now(TcSupport.zone(support.settings(org))).getYear() : req.year();
		if (req.keys() == null || req.keys().isEmpty()) {
			throw ApiException.badRequest("Choose at least one holiday.");
		}
		int added = 0;
		for (String key : req.keys()) {
			Preset pr = PRESETS.stream().filter(x -> x.key().equals(key)).findFirst()
					.orElseThrow(() -> ApiException.badRequest("Unknown holiday."));
			if (add(org, pr.name(), dateFor(pr.key(), year), pr.key(), true)) {
				added++;
			}
		}
		return added;
	}

	@Transactional
	public HolidayView create(UserPrincipal p, HolidayRequest req) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		String name = name(req);
		if (req.date() == null) {
			throw ApiException.badRequest("Choose the date.");
		}
		if (repo.existsByOrganizationIdAndHolidayDate(org, req.date())) {
			throw ApiException.conflict("There is already a holiday on " + req.date() + ".");
		}
		Holiday h = new Holiday();
		h.setOrganizationId(org);
		h.setHolidayDate(req.date());
		h.setName(name);
		boolean recurring = req.recurring() == null || req.recurring();
		h.setRecurring(recurring);
		h.setRuleKey(sameDayRule(req.date()));
		repo.save(h);
		return view(h);
	}

	@Transactional
	public HolidayView update(UserPrincipal p, UUID id, HolidayRequest req) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		Holiday h = load(org, id);
		h.setName(name(req));
		if (req.date() != null && !req.date().equals(h.getHolidayDate())) {
			if (repo.existsByOrganizationIdAndHolidayDate(org, req.date())) {
				throw ApiException.conflict("There is already a holiday on " + req.date() + ".");
			}
			h.setHolidayDate(req.date());
			// A moved holiday repeats on its new date
			if (h.getRuleKey() == null || !req.date().equals(dateFor(h.getRuleKey(), req.date().getYear()))) {
				h.setRuleKey(sameDayRule(req.date()));
			}
		}
		if (req.recurring() != null) {
			h.setRecurring(req.recurring());
		}
		repo.save(h);
		return view(h);
	}

	@Transactional
	public void delete(UserPrincipal p, UUID id) {
		support.requireAdmin(p);
		repo.delete(load(support.org(p), id));
	}

	/* ── Next year's holidays (yearly job) ──────────────────────────── */

	/** For each recurring holiday from this year, adds next year's if it isn't there yet. Returns how many were added. */
	@Transactional
	public int rollForward(LocalDate today) {
		int added = 0;
		for (Holiday h : repo.findByRecurringTrueAndHolidayDateBetween(today.minusDays(400), today.plusDays(400))) {
			if (h.getRuleKey() == null) {
				continue;
			}
			int next = ruleYear(h) + 1;
			LocalDate d = dateFor(h.getRuleKey(), next);
			if (d == null || d.isAfter(today.plusDays(400))) {
				continue;
			}
			if (!repo.findRule(h.getOrganizationId(), h.getRuleKey(), d.minusDays(3), d.plusDays(3)).isEmpty()) {
				continue;
			}
			try {
				if (add(h.getOrganizationId(), h.getName(), d, h.getRuleKey(), true)) {
					added++;
				}
			} catch (RuntimeException e) {
				log.warn("Could not add next year's {} for practice {}: {}", h.getName(), h.getOrganizationId(), e.getMessage());
			}
		}
		return added;
	}

	private boolean add(UUID org, String name, LocalDate d, String rule, boolean recurring) {
		if (d == null || repo.existsByOrganizationIdAndHolidayDate(org, d)) {
			return false;
		}
		Holiday h = new Holiday();
		h.setOrganizationId(org);
		h.setHolidayDate(d);
		h.setName(name);
		h.setRuleKey(rule);
		h.setRecurring(recurring);
		repo.save(h);
		return true;
	}

	private static String sameDayRule(LocalDate d) {
		return String.format("DATE_%02d_%02d", d.getMonthValue(), d.getDayOfMonth());
	}

	private static String name(HolidayRequest req) {
		String n = TcSupport.clean(req.name(), 120);
		if (n == null) {
			throw ApiException.badRequest("Give the holiday a name.");
		}
		return n;
	}

	private Holiday load(UUID org, UUID id) {
		return repo.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Holiday not found."));
	}

	static HolidayView view(Holiday h) {
		return new HolidayView(h.getId(), h.getHolidayDate(), h.getName(), h.getRuleKey(), h.isRecurring());
	}
}
