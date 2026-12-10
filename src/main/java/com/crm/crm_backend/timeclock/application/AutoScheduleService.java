package com.crm.crm_backend.timeclock.application;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.AvailabilityRequest;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.AvailabilityView;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.PatternRequest;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.PatternView;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.PatternsView;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.PublishResult;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.ScheduleRulesRequest;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.ScheduleRulesView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.Member;
import com.crm.crm_backend.timeclock.domain.Availability;
import com.crm.crm_backend.timeclock.domain.Holiday;
import com.crm.crm_backend.timeclock.domain.ScheduleShift;
import com.crm.crm_backend.timeclock.domain.ShiftPattern;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.infrastructure.AvailabilityRepository;
import com.crm.crm_backend.timeclock.infrastructure.ScheduleShiftRepository;
import com.crm.crm_backend.timeclock.infrastructure.ShiftPatternRepository;
import com.crm.crm_backend.timeclock.infrastructure.TcSettingsRepository;

/**
 * The parts of the schedule that run themselves: repeating patterns that keep the schedule filled a few weeks ahead,
 * weekly availability, publishing drafts in one go, and the schedule rules.
 */
@Service
public class AutoScheduleService {

	private static final int MAX_WEEKS_AHEAD = 12;
	private static final String LINK = "/app/timeclock/schedule";

	private final ShiftPatternRepository patterns;
	private final AvailabilityRepository availability;
	private final ScheduleShiftRepository shifts;
	private final TcSettingsRepository settingsRepo;
	private final TcSupport support;
	private final AlertService alerts;

	public AutoScheduleService(ShiftPatternRepository patterns, AvailabilityRepository availability, ScheduleShiftRepository shifts,
			TcSettingsRepository settingsRepo, TcSupport support, AlertService alerts) {
		this.patterns = patterns;
		this.availability = availability;
		this.shifts = shifts;
		this.settingsRepo = settingsRepo;
		this.support = support;
		this.alerts = alerts;
	}

	/* ── Patterns ───────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public PatternsView patterns(UserPrincipal p) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		TcSettings s = support.settings(org);
		Map<UUID, Member> members = support.allMembers(org);
		List<PatternView> list = patterns.findByOrganizationIdOrderByCreatedAtAsc(org).stream()
				.map(x -> view(x, members))
				.sorted((a, b) -> a.userName().compareToIgnoreCase(b.userName()))
				.toList();
		return new PatternsView(list, s.getScheduleWeeksAhead(), s.isPublishPatternShifts());
	}

	@Transactional
	public PatternView createPattern(UserPrincipal p, PatternRequest req) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		ShiftPattern x = new ShiftPattern();
		x.setOrganizationId(org);
		x.setCreatedBy(p.userId());
		apply(org, x, req);
		patterns.save(x);
		int made = generate(x, today(org), true);
		tellPerson(p, x, made, "set up");
		return view(x, support.allMembers(org));
	}

	/** Changing a pattern rebuilds its upcoming shifts (except ones a manager changed by hand). */
	@Transactional
	public PatternView updatePattern(UserPrincipal p, UUID id, PatternRequest req) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		ShiftPattern x = load(org, id);
		removeUpcoming(x);
		apply(org, x, req);
		x.setGeneratedUntil(null);
		patterns.save(x);
		int made = generate(x, today(org), true);
		tellPerson(p, x, made, "changed");
		return view(x, support.allMembers(org));
	}

	/** Deleting a pattern also removes its upcoming shifts (except ones changed by hand). */
	@Transactional
	public int deletePattern(UserPrincipal p, UUID id) {
		support.requireAdmin(p);
		ShiftPattern x = load(support.org(p), id);
		int removed = removeUpcoming(x);
		patterns.delete(x);
		return removed;
	}

	/** The daily job: keeps every pattern's shifts made up to the practice's weeks-ahead horizon. */
	@Transactional
	public int fillAhead(UUID org) {
		LocalDate today = today(org);
		int made = 0;
		for (ShiftPattern x : patterns.findByOrganizationIdOrderByCreatedAtAsc(org)) {
			made += generate(x, today, false);
		}
		return made;
	}

	public List<UUID> organizationsWithPatterns() {
		return patterns.organizations();
	}

	/**
	 * Makes the pattern's shifts from where it last stopped up to the horizon. Skips company holidays, days the person
	 * has approved time off, and times they already have a shift. Returns how many were made.
	 */
	int generate(ShiftPattern x, LocalDate today, boolean now) {
		UUID org = x.getOrganizationId();
		TcSettings s = support.settings(org);
		ZoneId zone = TcSupport.zone(s);
		LocalDate horizon = today.plusWeeks(Math.max(1, s.getScheduleWeeksAhead())).minusDays(1);
		LocalDate from = x.getStartsOn().isAfter(today) ? x.getStartsOn() : today;
		if (x.getGeneratedUntil() != null && !x.getGeneratedUntil().isBefore(from)) {
			from = x.getGeneratedUntil().plusDays(1);
		}
		LocalDate to = x.getEndsOn() != null && x.getEndsOn().isBefore(horizon) ? x.getEndsOn() : horizon;
		if (from.isAfter(to)) {
			return 0;
		}
		Map<LocalDate, TcSupport.DayOff> off = support.timeOff(org, x.getUserId(), from, to);
		List<LocalDate> holidays = support.holidays(org, from, to).stream().map(Holiday::getHolidayDate).toList();
		LocalDate anchor = TimeCalc.startOfWeek(x.getStartsOn(), TcSupport.rules(s).weekStart());
		Instant nowAt = Instant.now();
		int made = 0;
		for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
			if (!x.getWeekdays().contains(d.getDayOfWeek().getValue())) {
				continue;
			}
			long weeks = ChronoUnit.WEEKS.between(anchor, TimeCalc.startOfWeek(d, TcSupport.rules(s).weekStart()));
			if (weeks % Math.max(1, x.getEveryWeeks()) != 0 || holidays.contains(d)) {
				continue;
			}
			TcSupport.DayOff o = off.get(d);
			if (o != null && o.labels().stream().anyMatch(l -> !l.startsWith("Holiday:"))) {
				continue;
			}
			Instant a = d.atTime(x.getStartTime()).atZone(zone).toInstant();
			Instant b = (x.getEndTime().isAfter(x.getStartTime()) ? d : d.plusDays(1)).atTime(x.getEndTime()).atZone(zone).toInstant();
			if (!a.isAfter(nowAt) || !shifts.overlapping(org, x.getUserId(), a, b).isEmpty()) {
				continue;
			}
			ScheduleShift sh = new ScheduleShift();
			sh.setOrganizationId(org);
			sh.setUserId(x.getUserId());
			sh.setStartsAt(a);
			sh.setEndsAt(b);
			sh.setNote(x.getNote());
			sh.setPatternId(x.getId());
			sh.setCreatedBy(x.getCreatedBy());
			sh.setStatus(s.isPublishPatternShifts() ? ScheduleShift.PUBLISHED : ScheduleShift.DRAFT);
			shifts.save(sh);
			made++;
		}
		x.setGeneratedUntil(to);
		patterns.save(x);
		return made;
	}

	private int removeUpcoming(ShiftPattern x) {
		Instant now = Instant.now();
		List<ScheduleShift> list = shifts.findByOrganizationIdAndPatternIdAndStartsAtGreaterThan(x.getOrganizationId(), x.getId(), now)
				.stream().filter(sh -> !sh.isEdited()).toList();
		shifts.deleteAll(list);
		return list.size();
	}

	private void tellPerson(UserPrincipal p, ShiftPattern x, int made, String what) {
		if (made == 0 || x.getUserId().equals(p.userId()) || !support.settings(x.getOrganizationId()).isPublishPatternShifts()) {
			return;
		}
		alerts.notify(x.getOrganizationId(), x.getUserId(), new AlertService.Alert("SCHEDULE", "Your regular schedule was " + what,
				describe(x) + ". " + made + (made == 1 ? " shift was" : " shifts were") + " added to your schedule.", LINK));
	}

	private void apply(UUID org, ShiftPattern x, PatternRequest r) {
		if (r == null || r.userId() == null) {
			throw ApiException.badRequest("Choose who works this pattern.");
		}
		x.setUserId(support.member(org, r.userId()).userId());
		TreeSet<Integer> days = new TreeSet<>();
		if (r.weekdays() != null) {
			for (Integer d : r.weekdays()) {
				if (d != null && d >= 1 && d <= 7) {
					days.add(d);
				}
			}
		}
		if (days.isEmpty()) {
			throw ApiException.badRequest("Choose at least one day of the week.");
		}
		if (r.startTime() == null || r.endTime() == null) {
			throw ApiException.badRequest("Enter the start and end time.");
		}
		if (r.startTime().equals(r.endTime())) {
			throw ApiException.badRequest("The start and end time can't be the same.");
		}
		int every = r.everyWeeks() == null ? 1 : r.everyWeeks();
		if (every < 1 || every > 4) {
			throw ApiException.badRequest("Repeat every 1 to 4 weeks.");
		}
		LocalDate starts = r.startsOn() == null ? today(org) : r.startsOn();
		if (r.endsOn() != null && r.endsOn().isBefore(starts)) {
			throw ApiException.badRequest("The last day can't be before the first day.");
		}
		x.setWeekdays(new ArrayList<>(days));
		x.setStartTime(r.startTime().withSecond(0).withNano(0));
		x.setEndTime(r.endTime().withSecond(0).withNano(0));
		x.setEveryWeeks(every);
		x.setStartsOn(starts);
		x.setEndsOn(r.endsOn());
		x.setNote(TcSupport.clean(r.note(), 500));
	}

	private ShiftPattern load(UUID org, UUID id) {
		return patterns.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Pattern not found."));
	}

	private static PatternView view(ShiftPattern x, Map<UUID, Member> members) {
		Member m = members.get(x.getUserId());
		return new PatternView(x.getId(), x.getUserId(), m == null ? "Former member" : m.name(), x.getWeekdays(), x.getStartTime(),
				x.getEndTime(), x.getEveryWeeks(), x.getStartsOn(), x.getEndsOn(), x.getNote(), x.getGeneratedUntil(), length(x));
	}

	static long length(ShiftPattern x) {
		long m = Duration.between(x.getStartTime(), x.getEndTime()).toMinutes();
		return m > 0 ? m : m + 24 * 60;
	}

	private static final String[] DAY_NAMES = { "", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun" };

	static String describe(ShiftPattern x) {
		List<String> names = x.getWeekdays().stream().map(d -> DAY_NAMES[d]).toList();
		return String.join(", ", names) + " " + ShiftChecks.time(x.getStartTime()) + " – " + ShiftChecks.time(x.getEndTime())
				+ (x.getEveryWeeks() > 1 ? ", every " + x.getEveryWeeks() + " weeks" : "");
	}

	/* ── Availability ───────────────────────────────────────────────── */

	/** Staff see their own; managers see everyone's (or one person's). */
	@Transactional(readOnly = true)
	public List<AvailabilityView> availability(UserPrincipal p, UUID userId) {
		support.requireUseOrAdmin(p);
		UUID org = support.org(p);
		boolean admin = support.isAdmin(p);
		UUID only = admin ? userId : p.userId();
		Map<UUID, Member> members = support.allMembers(org);
		List<Availability> list = only == null ? availability.findByOrganizationIdOrderByWeekdayAscStartTimeAsc(org)
				: availability.findByOrganizationIdAndUserIdOrderByWeekdayAscStartTimeAsc(org, only);
		return list.stream().map(a -> view(a, members)).toList();
	}

	/** Everyone's availability, for the manager's schedule. */
	public List<AvailabilityView> availabilityAll(UUID org, Map<UUID, Member> members) {
		return availability.findByOrganizationIdOrderByWeekdayAscStartTimeAsc(org).stream().map(a -> view(a, members)).toList();
	}

	@Transactional
	public AvailabilityView addAvailability(UserPrincipal p, AvailabilityRequest r) {
		support.requireUseOrAdmin(p);
		UUID org = support.org(p);
		UUID user = r == null || r.userId() == null ? p.userId() : r.userId();
		if (!user.equals(p.userId())) {
			support.requireAdmin(p);
		}
		if (r == null || r.weekday() == null || r.weekday() < 1 || r.weekday() > 7) {
			throw ApiException.badRequest("Choose a day of the week.");
		}
		LocalTime a = r.startTime();
		LocalTime b = r.endTime();
		if ((a == null) != (b == null)) {
			throw ApiException.badRequest("Enter both times, or leave both empty for the whole day.");
		}
		if (a != null && a.equals(b)) {
			throw ApiException.badRequest("The start and end time can't be the same.");
		}
		Availability x = new Availability();
		x.setOrganizationId(org);
		x.setUserId(support.member(org, user).userId());
		x.setWeekday(r.weekday());
		x.setStartTime(a == null ? null : a.withSecond(0).withNano(0));
		x.setEndTime(b == null ? null : b.withSecond(0).withNano(0));
		x.setNote(TcSupport.clean(r.note(), 300));
		availability.save(x);
		if (user.equals(p.userId()) && !support.isAdmin(p)) {
			alerts.notifyManagers(org, user, new AlertService.Alert("AVAILABILITY", support.name(user) + " changed their availability",
					"Not available " + DAY_NAMES_FULL[x.getWeekday()] + (x.wholeDay() ? "" : " " + ShiftChecks.time(a) + " – " + ShiftChecks.time(b))
							+ ". The schedule now warns about shifts at that time.", LINK));
		}
		return view(x, support.allMembers(org));
	}

	@Transactional
	public void deleteAvailability(UserPrincipal p, UUID id) {
		support.requireUseOrAdmin(p);
		UUID org = support.org(p);
		Availability x = availability.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Not found."));
		if (!x.getUserId().equals(p.userId())) {
			support.requireAdmin(p);
		}
		availability.delete(x);
	}

	private static final String[] DAY_NAMES_FULL = { "", "Mondays", "Tuesdays", "Wednesdays", "Thursdays", "Fridays", "Saturdays", "Sundays" };

	private static AvailabilityView view(Availability a, Map<UUID, Member> members) {
		Member m = members.get(a.getUserId());
		return new AvailabilityView(a.getId(), a.getUserId(), m == null ? "Former member" : m.name(), a.getWeekday(), a.getStartTime(),
				a.getEndTime(), a.getNote());
	}

	/* ── Publishing ─────────────────────────────────────────────────── */

	/** Publishes every draft in the range and tells each person once. */
	@Transactional
	public PublishResult publish(UserPrincipal p, LocalDate from, LocalDate to) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		if (from == null || to == null || to.isBefore(from) || ChronoUnit.DAYS.between(from, to) > 62) {
			throw ApiException.badRequest("Choose a range of 62 days or less.");
		}
		ZoneId zone = TcSupport.zone(support.settings(org));
		List<ScheduleShift> drafts = shifts.findByOrganizationIdAndStartsAtGreaterThanEqualAndStartsAtLessThanOrderByStartsAtAsc(org,
				TcSupport.startOf(from, zone), TcSupport.startOf(to.plusDays(1), zone)).stream()
				.filter(sh -> !sh.isPublished())
				.toList();
		Map<UUID, Integer> perPerson = new HashMap<>();
		for (ScheduleShift sh : drafts) {
			sh.setStatus(ScheduleShift.PUBLISHED);
			shifts.save(sh);
			perPerson.merge(sh.getUserId(), 1, Integer::sum);
		}
		perPerson.forEach((user, n) -> {
			if (!user.equals(p.userId())) {
				alerts.notify(org, user, new AlertService.Alert("SCHEDULE", "Your schedule is out",
						n + (n == 1 ? " shift" : " shifts") + " between " + from + " and " + to + ". See them on your schedule.", LINK));
			}
		});
		return new PublishResult(drafts.size(), perPerson.size());
	}

	/* ── Rules ──────────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public ScheduleRulesView rules(UserPrincipal p) {
		support.requireAdmin(p);
		return rulesView(support.settings(support.org(p)), support.canEditSettings(p) || support.isAdmin(p));
	}

	@Transactional
	public ScheduleRulesView saveRules(UserPrincipal p, ScheduleRulesRequest r) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		TcSettings s = support.settings(org);
		if (r.weeksAhead() != null) {
			if (r.weeksAhead() < 1 || r.weeksAhead() > MAX_WEEKS_AHEAD) {
				throw ApiException.badRequest("Fill the schedule 1 to " + MAX_WEEKS_AHEAD + " weeks ahead.");
			}
			s.setScheduleWeeksAhead(r.weeksAhead());
		}
		if (r.publishPatternShifts() != null) {
			s.setPublishPatternShifts(r.publishPatternShifts());
		}
		if (r.autoApproveTrades() != null) {
			s.setAutoApproveTrades(r.autoApproveTrades());
		}
		if (r.openShiftOnTimeOff() != null) {
			s.setOpenShiftOnTimeOff(r.openShiftOnTimeOff());
		}
		if (r.minRestHours() != null && (r.minRestHours() < 0 || r.minRestHours() > 24)) {
			throw ApiException.badRequest("Rest between shifts must be 0 to 24 hours.");
		}
		s.setMinRestHours(r.minRestHours() == null || r.minRestHours() == 0 ? null : r.minRestHours());
		if (r.appointmentsPerStaff() != null && (r.appointmentsPerStaff() < 1 || r.appointmentsPerStaff() > 200)) {
			throw ApiException.badRequest("Appointments per person must be 1 to 200.");
		}
		s.setAppointmentsPerStaff(r.appointmentsPerStaff());
		settingsRepo.save(s);
		fillAhead(org);
		return rulesView(s, true);
	}

	private static ScheduleRulesView rulesView(TcSettings s, boolean canEdit) {
		return new ScheduleRulesView(s.getScheduleWeeksAhead(), s.isPublishPatternShifts(), s.isAutoApproveTrades(), s.isOpenShiftOnTimeOff(),
				s.getMinRestHours(), s.getAppointmentsPerStaff(), canEdit);
	}

	private LocalDate today(UUID org) {
		return LocalDate.now(TcSupport.zone(support.settings(org)));
	}
}
