package com.crm.crm_backend.timeclock.application;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.crm.crm_backend.operations.domain.EmploymentStatus;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.timeclock.domain.Availability;
import com.crm.crm_backend.timeclock.domain.ScheduleShift;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.infrastructure.AvailabilityRepository;
import com.crm.crm_backend.timeclock.infrastructure.ScheduleShiftRepository;

/**
 * The checks a shift has to pass before it is given to someone without a manager: no overlap, no approved time off,
 * inside their availability, enough rest between shifts, no overtime, the right role, and a current license.
 * Load a {@link Context} once for a range and check many shifts against it.
 */
@Component
public class ShiftChecks {

	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE MMM d");
	private static final DateTimeFormatter LONG_DAY = DateTimeFormatter.ofPattern("MMM d, yyyy");

	private final ScheduleShiftRepository shifts;
	private final AvailabilityRepository availability;
	private final StaffMemberRepository staff;
	private final PolicyResolver policies;
	private final TcSupport support;

	public ShiftChecks(ScheduleShiftRepository shifts, AvailabilityRepository availability, StaffMemberRepository staff,
			PolicyResolver policies, TcSupport support) {
		this.shifts = shifts;
		this.availability = availability;
		this.staff = staff;
		this.policies = policies;
		this.support = support;
	}

	/** Everything the checks need for shifts between {@code from} and {@code to}, loaded once. */
	public final class Context {
		final UUID org;
		final TcSettings settings;
		final ZoneId zone;
		final TimeCalc.Rules rules;
		final List<ScheduleShift> all;
		final Map<UUID, List<Availability>> avail;
		final Map<UUID, Map<LocalDate, TcSupport.DayOff>> off;
		final Map<UUID, StaffMember> staffByUser;
		final Map<UUID, String> roleKeys;

		Context(UUID org, LocalDate from, LocalDate to) {
			this.org = org;
			this.settings = support.settings(org);
			this.zone = TcSupport.zone(settings);
			this.rules = TcSupport.rules(settings);
			// Whole workweeks (for overtime) plus a day each side (for rest between shifts).
			LocalDate a = TimeCalc.startOfWeek(from, rules.weekStart()).minusDays(1);
			LocalDate b = TimeCalc.startOfWeek(to, rules.weekStart()).plusDays(7);
			this.all = new ArrayList<>(shifts.findByOrganizationIdAndStartsAtGreaterThanEqualAndStartsAtLessThanOrderByStartsAtAsc(
					org, TcSupport.startOf(a, zone), TcSupport.startOf(b.plusDays(1), zone)));
			this.avail = availability.findByOrganizationIdOrderByWeekdayAscStartTimeAsc(org).stream()
					.collect(Collectors.groupingBy(Availability::getUserId));
			this.off = support.timeOffAll(org, a, b);
			this.staffByUser = staff.findByOrganizationIdAndUserIdIsNotNull(org).stream()
					.collect(Collectors.toMap(StaffMember::getUserId, Function.identity(), (x, y) -> x));
			Map<UUID, String> keys = new HashMap<>();
			policies.resolveAll(org).forEach((u, r) -> keys.put(u, r.roleKey()));
			this.roleKeys = keys;
		}

		public ZoneId zone() {
			return zone;
		}

		public TcSettings settings() {
			return settings;
		}

		public String roleKey(UUID user) {
			return roleKeys.get(user);
		}

		/** Minutes scheduled for this person in the workweek that holds {@code day} (drafts included). */
		public long weekMinutes(UUID user, LocalDate day, UUID ignoreShift) {
			LocalDate ws = TimeCalc.startOfWeek(day, rules.weekStart());
			return all.stream()
					.filter(s -> s.getUserId().equals(user) && !s.getId().equals(ignoreShift))
					.filter(s -> {
						LocalDate d = s.getStartsAt().atZone(zone).toLocalDate();
						return !d.isBefore(ws) && d.isBefore(ws.plusDays(7));
					})
					.mapToLong(s -> Duration.between(s.getStartsAt(), s.getEndsAt()).toMinutes())
					.sum();
		}

		/** Adds a shift made during this check run, so later checks see it. */
		public void add(ScheduleShift sh) {
			all.add(sh);
		}

		public void forget(UUID shiftId) {
			all.removeIf(s -> s.getId().equals(shiftId));
		}
	}

	public Context load(UUID org, LocalDate from, LocalDate to) {
		return new Context(org, from, to);
	}

	/**
	 * Why {@code user} shouldn't work {@code start}–{@code end}; empty when it passes every check.
	 *
	 * @param ignoreShift the shift being moved or checked itself (not counted against itself)
	 * @param allowedRoles role keys that may work it; empty = anyone
	 */
	public List<String> problems(Context c, UUID user, Instant start, Instant end, UUID ignoreShift, Collection<String> allowedRoles) {
		List<String> out = new ArrayList<>();
		ZoneId zone = c.zone;
		LocalDate day = start.atZone(zone).toLocalDate();
		List<ScheduleShift> theirs = c.all.stream()
				.filter(s -> s.getUserId().equals(user) && !s.getId().equals(ignoreShift))
				.toList();

		// 1. Already working then.
		theirs.stream()
				.filter(s -> s.getStartsAt().isBefore(end) && s.getEndsAt().isAfter(start))
				.findFirst()
				.ifPresent(s -> out.add("Already working " + TimeText.span(s.getStartsAt(), s.getEndsAt(), zone)));

		// 2. Approved time off (company holidays don't count: working one just pays the premium).
		for (LocalDate d = day; !d.isAfter(end.minusSeconds(1).atZone(zone).toLocalDate()); d = d.plusDays(1)) {
			TcSupport.DayOff o = c.off.getOrDefault(user, Map.of()).get(d);
			if (o != null && o.labels().stream().anyMatch(l -> !l.startsWith("Holiday:"))) {
				out.add("Has approved time off on " + DAY.format(d));
				break;
			}
		}

		// 3. Marked as not available.
		String na = unavailable(c.avail.getOrDefault(user, List.of()), start, end, zone);
		if (na != null) {
			out.add(na);
		}

		// 4. Too little rest between shifts.
		Integer rest = c.settings.getMinRestHours();
		if (rest != null && rest > 0) {
			Duration need = Duration.ofHours(rest);
			for (ScheduleShift s : theirs) {
				Duration gap = s.getEndsAt().isAfter(start) ? Duration.between(end, s.getStartsAt()) : Duration.between(s.getEndsAt(), start);
				if (!gap.isNegative() && gap.compareTo(need) < 0) {
					out.add("Only " + hours(gap.toMinutes()) + " rest " + (s.getEndsAt().isAfter(start) ? "before" : "after")
							+ " the shift " + TimeText.span(s.getStartsAt(), s.getEndsAt(), zone) + " (needs " + rest + "h)");
					break;
				}
			}
		}

		// 5. Overtime.
		long len = Duration.between(start, end).toMinutes();
		Integer weekly = c.rules.weeklyOtMinutes();
		if (weekly != null && weekly > 0) {
			long total = c.weekMinutes(user, day, ignoreShift) + len;
			if (total > weekly) {
				out.add("Would be " + hours(total) + " this week (overtime after " + hours(weekly) + ")");
			}
		}
		Integer daily = c.rules.dailyOtMinutes();
		if (daily != null && daily > 0) {
			long dayTotal = len + theirs.stream()
					.filter(s -> s.getStartsAt().atZone(zone).toLocalDate().equals(day))
					.mapToLong(s -> Duration.between(s.getStartsAt(), s.getEndsAt()).toMinutes())
					.sum();
			if (dayTotal > daily) {
				out.add("Would be " + hours(dayTotal) + " on " + DAY.format(day) + " (overtime after " + hours(daily) + ")");
			}
		}

		// 6. Role.
		if (allowedRoles != null && !allowedRoles.isEmpty() && !allowedRoles.contains(c.roleKeys.get(user))) {
			out.add("Their role can't take this shift");
		}

		// 7. Staff record: status, last day and licenses.
		StaffMember st = c.staffByUser.get(user);
		if (st != null) {
			if (st.getStatus() == EmploymentStatus.INACTIVE || st.getStatus() == EmploymentStatus.SUSPENDED) {
				out.add("Staff record is " + st.getStatus().name().toLowerCase(Locale.ROOT));
			}
			if (st.getTermDate() != null && day.isAfter(st.getTermDate())) {
				out.add("Last day was " + LONG_DAY.format(st.getTermDate()));
			}
			expired(out, "License", st.getLicenseExpiresOn(), day);
			expired(out, "DEA registration", st.getDeaExpiresOn(), day);
			expired(out, "Board certification", st.getBoardExpiresOn(), day);
		}
		return out;
	}

	private static void expired(List<String> out, String what, LocalDate on, LocalDate day) {
		if (on != null && on.isBefore(day)) {
			out.add(what + " expired " + LONG_DAY.format(on));
		}
	}

	/** A message when the shift falls in a time the person marked as not available, else null. */
	static String unavailable(List<Availability> list, Instant start, Instant end, ZoneId zone) {
		if (list.isEmpty()) {
			return null;
		}
		ZonedDateTime s = start.atZone(zone);
		ZonedDateTime e = end.atZone(zone);
		for (LocalDate d = s.toLocalDate(); !d.isAfter(e.toLocalDate()); d = d.plusDays(1)) {
			int dow = d.getDayOfWeek().getValue();
			for (Availability a : list) {
				if (a.getWeekday() != dow) {
					continue;
				}
				String dayName = d.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.US) + "s";
				if (a.wholeDay()) {
					return "Not available on " + dayName;
				}
				ZonedDateTime ua = d.atTime(a.getStartTime()).atZone(zone);
				ZonedDateTime ub = (a.getEndTime().isAfter(a.getStartTime()) ? d : d.plusDays(1)).atTime(a.getEndTime()).atZone(zone);
				if (ua.isBefore(e) && ub.isAfter(s)) {
					return "Not available " + dayName + " " + time(a.getStartTime()) + " – " + time(a.getEndTime());
				}
			}
		}
		return null;
	}

	static String time(LocalTime t) {
		return t.format(DateTimeFormatter.ofPattern("h:mm a", Locale.US));
	}

	static String hours(long minutes) {
		long h = minutes / 60;
		long m = minutes % 60;
		return m == 0 ? h + "h" : h + "h " + m + "m";
	}
}
