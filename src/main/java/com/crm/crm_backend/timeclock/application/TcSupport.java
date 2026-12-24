package com.crm.crm_backend.timeclock.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.crm.crm_backend.organization.application.PracticeRoles;
import com.crm.crm_backend.organization.application.RolePermissions;
import com.crm.crm_backend.timeclock.domain.Holiday;
import com.crm.crm_backend.timeclock.domain.PayRate;
import com.crm.crm_backend.timeclock.infrastructure.HolidayRepository;
import com.crm.crm_backend.timeclock.domain.ScheduleShift;
import com.crm.crm_backend.timeclock.infrastructure.PayRateRepository;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.EntryView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.Member;
import com.crm.crm_backend.timeclock.domain.PtoRequest;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.domain.TimeEntry;
import com.crm.crm_backend.timeclock.domain.Timesheet;
import com.crm.crm_backend.timeclock.infrastructure.PtoRequestRepository;
import com.crm.crm_backend.timeclock.infrastructure.TcSettingsRepository;
import com.crm.crm_backend.timeclock.infrastructure.TimesheetRepository;

/** Shared Time Clock helpers: permissions, the practice's rules, members, locks and time off by day. */
@Component
public class TcSupport implements com.crm.crm_backend.shared.security.OwnTimeTracking {

	private static final String OWNER = "OWNER";

	/** Every practice member: punch, own timesheet, own time off. */
	public static final String USE = "timeclock";
	/** Owner, admin, office manager and HR: team time, approvals, edits for others, payroll. */
	public static final String ADMIN = "tcadmin";
	/** Owner and admin: change pay period and overtime rules. */
	public static final String SETTINGS = "settings";

	/** Time off types that are paid (UNPAID is tracked but not paid). */
	static final List<String> PTO_TYPES = List.of("VACATION", "SICK", "PERSONAL", "BEREAVEMENT", "HOLIDAY", "UNPAID");

	private final TcSettingsRepository settingsRepo;
	private final MembershipRepository memberships;
	private final UserRepository users;
	private final TimesheetRepository timesheets;
	private final com.crm.crm_backend.billing.application.EntitlementService entitlements;
	private final PtoRequestRepository pto;

	private final PracticeRoles practiceRoles;
	private final PayRateRepository payRates;
	private final RolePermissions rolePermissions;
	private final PolicyResolver policies;
	private final HolidayRepository holidays;
	private final com.crm.crm_backend.timeclock.infrastructure.PayPeriodRepository payPeriods;

	public TcSupport(TcSettingsRepository settingsRepo, MembershipRepository memberships, UserRepository users,
			TimesheetRepository timesheets, PtoRequestRepository pto, PracticeRoles practiceRoles, PayRateRepository payRates,
			RolePermissions rolePermissions, PolicyResolver policies, HolidayRepository holidays,
			com.crm.crm_backend.timeclock.infrastructure.PayPeriodRepository payPeriods,
			com.crm.crm_backend.billing.application.EntitlementService entitlements) {
		this.entitlements = entitlements;
		this.payPeriods = payPeriods;
		this.policies = policies;
		this.holidays = holidays;
		this.practiceRoles = practiceRoles;
		this.payRates = payRates;
		this.rolePermissions = rolePermissions;
		this.settingsRepo = settingsRepo;
		this.memberships = memberships;
		this.users = users;
		this.timesheets = timesheets;
		this.pto = pto;
	}

	/** For background jobs: is Time Clock part of the practice's plan now? */
	public boolean moduleOn(UUID org) {
		return entitlements.works(org, com.crm.crm_backend.billing.domain.BillingModule.TIME_CLOCK);
	}

	/* ── Access ─────────────────────────────────────────────────────── */

	public void require(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, USE);
	}

	/** Own time clock or managing others: pages for either may read shared things like settings. */
	public void requireUseOrAdmin(UserPrincipal p) {
		RoleGuard.requireAny(p, USE, ADMIN);
	}

	public void requireAdmin(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, ADMIN);
	}

	public boolean isAdmin(UserPrincipal p) {
		return has(p, ADMIN);
	}

	public boolean canEditSettings(UserPrincipal p) {
		return has(p, SETTINGS);
	}

	private static boolean has(UserPrincipal p, String perm) {
		try {
			RoleGuard.requireOrgAccess(p, perm);
			return true;
		} catch (ApiException e) {
			return false;
		}
	}

	/** Managers approve other people's time; only the owner may approve their own. */
	public void requireMayDecideFor(UserPrincipal p, UUID subject) {
		requireAdmin(p);
		if (p.userId().equals(subject) && !"OWNER".equalsIgnoreCase(p.role())) {
			throw ApiException.forbidden("You can't approve your own time. Another manager has to.");
		}
	}

	public UUID org(UserPrincipal p) {
		return p.organizationId();
	}

	/* ── Rules ──────────────────────────────────────────────────────── */

	/** The practice's settings, or the defaults (not saved) until someone changes them. */
	public TcSettings settings(UUID org) {
		return settingsRepo.findById(org).orElseGet(() -> {
			TcSettings s = new TcSettings();
			s.setOrganizationId(org);
			ZoneId zone = ZoneId.of(s.getTimezone());
			s.setPeriodAnchor(TimeCalc.startOfWeek(LocalDate.now(zone), DayOfWeek.MONDAY));
			return s;
		});
	}

	public static ZoneId zone(TcSettings s) {
		try {
			return ZoneId.of(s.getTimezone());
		} catch (Exception e) {
			return ZoneId.of("America/New_York");
		}
	}

	public static TimeCalc.Rules rules(TcSettings s) {
		return new TimeCalc.Rules(zone(s), DayOfWeek.valueOf(s.getWeekStart()), minutes(s.getDailyOtHours()),
				minutes(s.getWeeklyOtHours()), s.getRoundingMinutes(), s.getRestBreakMinutes(), s.isRestBreakPaid(),
				minutes(s.getDailyDtHours()));
	}

	/** The practice's rules for one person: no overtime for overtime-exempt (salaried) people. */
	public static TimeCalc.Rules rulesFor(TcSettings s, UUID user, Set<UUID> exempt) {
		TimeCalc.Rules r = rules(s);
		return exempt.contains(user) ? r.withoutOvertime() : r;
	}

	/** People whose latest pay rate on or before {@code day} is marked overtime-exempt. */
	public Set<UUID> exemptOn(UUID org, LocalDate day) {
		Map<UUID, PayRate> latest = new HashMap<>();
		for (PayRate r : payRates.findByOrganizationIdOrderByEffectiveFromAsc(org)) {
			if (!r.getEffectiveFrom().isAfter(day)) {
				latest.put(r.getUserId(), r);
			}
		}
		Set<UUID> out = new HashSet<>();
		latest.forEach((u, r) -> {
			if (r.isOtExempt()) {
				out.add(u);
			}
		});
		return out;
	}

	/** People who manage time (hold "tcadmin" under the practice's role settings). */
	public List<UUID> managers(UUID org) {
		return memberships.findByOrganizationId(org).stream()
				.filter(m -> rolePermissions.effective(org, m.getRole().name(), m.getCustomRoleId()).contains(ADMIN))
				.map(Membership::getUserId)
				.toList();
	}

	public Optional<String> email(UUID userId) {
		return users.findById(userId).map(User::getEmail);
	}

	private static Integer minutes(BigDecimal hours) {
		return hours == null ? null : hours.multiply(BigDecimal.valueOf(60)).setScale(0, RoundingMode.HALF_UP).intValue();
	}

	public static TimeCalc.Period period(TcSettings s, LocalDate day) {
		return TimeCalc.periodFor(day, s.getPayPeriod(), s.getPeriodAnchor());
	}

	public static Instant startOf(LocalDate day, ZoneId zone) {
		return day.atStartOfDay(zone).toInstant();
	}

	/* ── People ─────────────────────────────────────────────────────── */

	@Override
	public boolean tracksOwnTime(UUID organizationId, String role) {
		return tracksTime(organizationId, role);
	}

	/**
	 * People who track time, by user id, sorted by name: everyone, except owners when the practice turned
	 * "owner tracks time" off. Use for schedules, timesheets, payroll, attendance and pickers.
	 */
	public Map<UUID, Member> members(UUID org) {
		if (settings(org).isOwnerTracksTime()) {
			return allMembers(org);
		}
		Map<UUID, Member> out = new LinkedHashMap<>(allMembers(org));
		out.values().removeIf(m -> OWNER.equals(m.role()));
		return out;
	}

	/** Does someone with this role track their own time? */
	public boolean tracksTime(UUID org, String role) {
		return !OWNER.equalsIgnoreCase(role) || settings(org).isOwnerTracksTime();
	}

	/** Clocking in, asking for time off, submitting a timesheet: only for people who track time. */
	public void requireTracksTime(UserPrincipal p) {
		require(p);
		if (!tracksTime(org(p), p.role())) {
			throw ApiException.forbidden("Owners don't track their own time here. To clock in yourself, turn on "
					+ "\"Owners track their own time\" in Time Clock settings.");
		}
	}

	/** Shifts, entries and time off can only be given to someone who tracks time. */
	public void requireTracked(UUID org, UUID userId) {
		Member m = member(org, userId);
		if (!tracksTime(org, m.role())) {
			throw ApiException.badRequest(m.name() + " is an owner and doesn't track time. Turn on \"Owners track their own time\" in "
					+ "Time Clock settings first.");
		}
	}

	/** Every practice member by user id, sorted by name (for showing names on old records). */
	public Map<UUID, Member> allMembers(UUID org) {
		List<Membership> list = memberships.findByOrganizationId(org);
		Map<String, String> names = practiceRoles.labels(org);
		Map<UUID, User> byId = users.findAllById(list.stream().map(Membership::getUserId).toList()).stream()
				.collect(Collectors.toMap(User::getId, Function.identity()));
		return list.stream()
				.filter(m -> byId.containsKey(m.getUserId()))
				.map(m -> {
					User u = byId.get(m.getUserId());
					return new Member(u.getId(), u.getFullName(), u.getEmail(), m.getRole().name(), roleName(names, m));
				})
				.sorted(Comparator.comparing(Member::name, String.CASE_INSENSITIVE_ORDER))
				.collect(Collectors.toMap(Member::userId, Function.identity(), (a, b) -> a, LinkedHashMap::new));
	}

	public Member member(UUID org, UUID userId) {
		return memberships.findByUserIdAndOrganizationId(userId, org)
				.flatMap(m -> users.findById(userId).map(u -> new Member(u.getId(), u.getFullName(), u.getEmail(), m.getRole().name(),
						roleName(practiceRoles.labels(org), m))))
				.orElseThrow(() -> ApiException.notFound("That person isn't a member of this practice."));
	}

	private static String roleName(Map<String, String> names, Membership m) {
		String key = PracticeRoles.keyOf(m.getRole(), m.getCustomRoleId());
		return names.getOrDefault(key, PracticeRoles.defaultName(m.getRole().name()));
	}

	public String name(UUID userId) {
		return users.findById(userId).map(User::getFullName).orElse("Former member");
	}

	/* ── Locks ──────────────────────────────────────────────────────── */

	/** Approval status of the pay period that contains {@code day} for this person. */
	/** True when the pay period holding {@code day} was closed for payroll. */
	public boolean periodClosed(UUID org, LocalDate day) {
		return payPeriods.existsByOrganizationIdAndPeriodStartLessThanEqualAndPeriodEndGreaterThanEqual(org, day, day);
	}

	public String statusOn(UUID org, UUID userId, LocalDate day) {
		return timesheets.findByOrganizationIdAndUserIdAndPeriodStartLessThanEqualAndPeriodEndGreaterThanEqual(org, userId, day, day)
				.stream().map(Timesheet::getStatus).findFirst().orElse(Timesheet.OPEN);
	}

	/**
	 * Refuses a change to a day whose timesheet is approved (by anyone) or submitted (by the
	 * employee — managers may still correct a submitted timesheet before approving it).
	 */
	public void requireEditable(UUID org, UUID userId, LocalDate day, boolean admin) {
		if (periodClosed(org, day)) {
			throw ApiException.conflict("That pay period is closed and went to payroll. A manager has to reopen the period first.");
		}
		String status = statusOn(org, userId, day);
		if (Timesheet.APPROVED.equals(status)) {
			throw ApiException.conflict("That pay period is already approved. A manager has to reopen it before the time can change.");
		}
		if (Timesheet.SUBMITTED.equals(status) && !admin) {
			throw ApiException.conflict("That timesheet is submitted for approval. Ask your manager to send it back if something needs fixing.");
		}
	}

	/* ── Time off by day ────────────────────────────────────────────── */

	public record DayOff(long minutes, List<String> labels) {
	}

	/**
	 * Approved time off per day for one person in [from, to], plus paid company holidays from their policy.
	 * Hours are spread evenly over the request's days.
	 */
	public Map<LocalDate, DayOff> timeOff(UUID org, UUID userId, LocalDate from, LocalDate to) {
		Map<LocalDate, DayOff> out = timeOff(pto.findByOrganizationIdAndUserIdOrderByStartDateDesc(org, userId), from, to);
		List<Holiday> days = holidays.findByOrganizationIdAndHolidayDateBetweenOrderByHolidayDateAsc(org, from, to);
		if (!days.isEmpty()) {
			addHolidays(out, days, policies.resolve(org, userId));
		}
		return out;
	}

	/** Approved time off (and paid holidays) per person per day in [from, to]. */
	public Map<UUID, Map<LocalDate, DayOff>> timeOffAll(UUID org, LocalDate from, LocalDate to) {
		Map<UUID, List<PtoRequest>> byUser = pto.findByOrganizationIdOrderByStartDateDesc(org).stream()
				.collect(Collectors.groupingBy(PtoRequest::getUserId));
		Map<UUID, Map<LocalDate, DayOff>> out = new HashMap<>();
		byUser.forEach((user, list) -> out.put(user, timeOff(list, from, to)));
		List<Holiday> days = holidays.findByOrganizationIdAndHolidayDateBetweenOrderByHolidayDateAsc(org, from, to);
		if (!days.isEmpty()) {
			policies.resolveAll(org).forEach((user, r) -> {
				Map<LocalDate, DayOff> mine = new HashMap<>(out.getOrDefault(user, Map.of()));
				addHolidays(mine, days, r);
				if (!mine.isEmpty()) {
					out.put(user, mine);
				}
			});
		}
		return out;
	}

	/** Company holidays in [from, to]. */
	public List<Holiday> holidays(UUID org, LocalDate from, LocalDate to) {
		return holidays.findByOrganizationIdAndHolidayDateBetweenOrderByHolidayDateAsc(org, from, to);
	}

	private static void addHolidays(Map<LocalDate, DayOff> out, List<Holiday> days, PolicyResolver.Resolved r) {
		for (Holiday h : days) {
			long minutes = PolicyResolver.holidayMinutes(r, h.getHolidayDate());
			if (r == null || r.policy() == null || (r.hireDate() != null && h.getHolidayDate().isBefore(r.hireDate()))) {
				continue;
			}
			DayOff before = out.get(h.getHolidayDate());
			List<String> labels = new ArrayList<>(before == null ? List.of() : before.labels());
			labels.add("Holiday: " + h.getName());
			out.put(h.getHolidayDate(), new DayOff((before == null ? 0 : before.minutes()) + minutes, labels));
		}
	}

	private static Map<LocalDate, DayOff> timeOff(List<PtoRequest> requests, LocalDate from, LocalDate to) {
		Map<LocalDate, Long> minutes = new HashMap<>();
		Map<LocalDate, List<String>> labels = new HashMap<>();
		for (PtoRequest r : requests) {
			if (!PtoRequest.APPROVED.equals(r.getStatus()) || r.getEndDate().isBefore(from) || r.getStartDate().isAfter(to)) {
				continue;
			}
			long days = ChronoUnit.DAYS.between(r.getStartDate(), r.getEndDate()) + 1;
			long perDay = r.getHours().multiply(BigDecimal.valueOf(60)).divide(BigDecimal.valueOf(days), 0, RoundingMode.HALF_UP).longValue();
			boolean paid = !"UNPAID".equals(r.getPtoType());
			for (LocalDate d = r.getStartDate(); !d.isAfter(r.getEndDate()); d = d.plusDays(1)) {
				if (d.isBefore(from) || d.isAfter(to)) {
					continue;
				}
				if (paid) {
					minutes.merge(d, perDay, Long::sum);
				}
				labels.computeIfAbsent(d, k -> new ArrayList<>()).add(label(r.getPtoType()));
			}
		}
		Map<LocalDate, DayOff> out = new HashMap<>();
		labels.forEach((d, l) -> out.put(d, new DayOff(minutes.getOrDefault(d, 0L), l)));
		return out;
	}

	public static String label(String type) {
		return switch (type) {
			case "VACATION" -> "Vacation";
			case "SICK" -> "Sick";
			case "PERSONAL" -> "Personal";
			case "BEREAVEMENT" -> "Bereavement";
			case "HOLIDAY" -> "Holiday";
			case "UNPAID" -> "Unpaid leave";
			default -> type;
		};
	}

	/* ── Views ──────────────────────────────────────────────────────── */

	public static EntryView view(TimeEntry e, String userName, TcSettings s, Instant now, boolean locked) {
		return view(e, userName, s, now, locked, List.of());
	}

	/** {@code schedule}: the person's scheduled shifts around the entry, to work out late / left early. */
	public static EntryView view(TimeEntry e, String userName, TcSettings s, Instant now, boolean locked, List<ScheduleShift> schedule) {
		ZoneId zone = zone(s);
		TimeCalc.Rules r = rules(s);
		ScheduleShift plan = match(e, schedule, zone);
		long late = 0;
		long early = 0;
		if (plan != null) {
			late = lateBy(e.getClockIn(), plan.getStartsAt(), s.getLateGraceMinutes());
			if (e.getClockOut() != null) {
				long m = Duration.between(e.getClockOut(), plan.getEndsAt()).toMinutes();
				early = m > s.getLateGraceMinutes() ? m : 0;
			}
		}
		return new EntryView(e.getId(), e.getUserId(), userName, TimeCalc.workDate(e, zone), e.getClockIn(), e.getClockOut(),
				TimeCalc.breakMinutes(e, now, r), TimeCalc.paidBreakMinutes(e, now, r), e.getBreakStartedAt(),
				e.getBreakStartedAt() == null ? null : (e.getBreakType() == null ? TimeEntry.MEAL : e.getBreakType()),
				TimeCalc.workedMinutes(e, now, r), e.getNote(), e.getSource(), e.isEdited(), locked, e.isMealTaken(), e.isMealWaived(),
				e.getBreakOverMinutes(), e.isAutoClosed(), plan == null ? null : plan.getStartsAt(), plan == null ? null : plan.getEndsAt(),
				late, early);
	}

	/** Minutes late, or 0 when within the grace period. */
	public static long lateBy(Instant punch, Instant start, int grace) {
		long m = Duration.between(start, punch).toMinutes();
		return m > grace ? m : 0;
	}

	/** The scheduled shift an entry belongs to: the one it overlaps most, else the nearest one that day. */
	public static ScheduleShift match(TimeEntry e, List<ScheduleShift> schedule, ZoneId zone) {
		if (schedule == null || schedule.isEmpty()) {
			return null;
		}
		Instant in = e.getClockIn();
		Instant out = e.getClockOut() == null ? Instant.now() : e.getClockOut();
		LocalDate day = TimeCalc.workDate(e, zone);
		ScheduleShift best = null;
		long bestScore = Long.MIN_VALUE;
		for (ScheduleShift sh : schedule) {
			if (!sh.getUserId().equals(e.getUserId())) {
				continue;
			}
			long overlap = Duration.between(max(in, sh.getStartsAt()), min(out, sh.getEndsAt())).toMinutes();
			boolean sameDay = sh.getStartsAt().atZone(zone).toLocalDate().equals(day);
			if (overlap <= 0 && !sameDay) {
				continue;
			}
			long score = overlap > 0 ? 1_000_000 + overlap : -Math.abs(Duration.between(in, sh.getStartsAt()).toMinutes());
			if (score > bestScore) {
				bestScore = score;
				best = sh;
			}
		}
		return best;
	}

	private static Instant max(Instant a, Instant b) {
		return a.isAfter(b) ? a : b;
	}

	private static Instant min(Instant a, Instant b) {
		return a.isBefore(b) ? a : b;
	}

	public static String clean(String v, int max) {
		if (v == null || v.isBlank()) {
			return null;
		}
		String t = v.trim();
		return t.length() > max ? t.substring(0, max) : t;
	}

	public static <T> Optional<T> first(List<T> list) {
		return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
	}
}
