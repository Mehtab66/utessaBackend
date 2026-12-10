package com.crm.crm_backend.timeclock.application;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.crm.domain.Appointment;
import com.crm.crm_backend.crm.domain.AppointmentStatus;
import com.crm.crm_backend.crm.infrastructure.AppointmentRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.CoverageDay;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.CopyWeekRequest;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.Member;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.ScheduleView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.ShiftRequest;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.ShiftView;
import com.crm.crm_backend.timeclock.domain.ScheduleShift;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.infrastructure.ScheduleShiftRepository;

/** Planned shifts. Managers build the schedule; everyone sees their own. Punches are compared against it. */
@Service
public class ScheduleService {

	private static final Duration MAX_SHIFT = Duration.ofHours(24);
	private static final int MAX_RANGE_DAYS = 62;

	private static final java.util.Set<AppointmentStatus> BOOKED = java.util.EnumSet.of(AppointmentStatus.SCHEDULED,
			AppointmentStatus.CONFIRMED, AppointmentStatus.CHECKED_IN, AppointmentStatus.COMPLETED);

	private final ScheduleShiftRepository shifts;
	private final TcSupport support;
	private final AlertService alerts;
	private final ShiftChecks checks;
	private final OpenShiftService open;
	private final AutoScheduleService auto;
	private final AppointmentRepository appointments;

	public ScheduleService(ScheduleShiftRepository shifts, TcSupport support, AlertService alerts, ShiftChecks checks, OpenShiftService open,
			AutoScheduleService auto, AppointmentRepository appointments) {
		this.shifts = shifts;
		this.support = support;
		this.alerts = alerts;
		this.checks = checks;
		this.open = open;
		this.auto = auto;
		this.appointments = appointments;
	}

	/* ── Reading ────────────────────────────────────────────────────── */

	/** Managers see everyone (or one person with {@code userId}); staff see only their own shifts. */
	@Transactional(readOnly = true)
	public ScheduleView view(UserPrincipal p, LocalDate from, LocalDate to, UUID userId) {
		support.requireUseOrAdmin(p);
		UUID org = support.org(p);
		TcSettings s = support.settings(org);
		ZoneId zone = TcSupport.zone(s);
		boolean admin = support.isAdmin(p);
		LocalDate start = from == null ? TimeCalc.startOfWeek(LocalDate.now(zone), TcSupport.rules(s).weekStart()) : from;
		LocalDate end = to == null ? start.plusDays(6) : to;
		if (end.isBefore(start)) {
			throw ApiException.badRequest("The end date can't be before the start date.");
		}
		if (ChronoUnit.DAYS.between(start, end) + 1 > MAX_RANGE_DAYS) {
			throw ApiException.badRequest("Choose a range of " + MAX_RANGE_DAYS + " days or less.");
		}
		UUID only = admin ? userId : p.userId();
		Map<UUID, Member> members = support.allMembers(org);
		List<ScheduleShift> list = admin ? all(org, only, start, end, zone) : between(org, only, start, end, zone);
		List<Member> people = admin ? List.copyOf(support.members(org).values())
				: members.values().stream().filter(m -> m.userId().equals(p.userId())).toList();
		ShiftChecks.Context c = checks.load(org, start, end);
		Map<UUID, UUID> offers = open.offers(org);
		Instant now = Instant.now();
		List<ShiftView> views = list.stream().map(sh -> {
			List<String> problems = admin && sh.getEndsAt().isAfter(now)
					? checks.problems(c, sh.getUserId(), sh.getStartsAt(), sh.getEndsAt(), sh.getId(), List.of())
					: List.of();
			return view(sh, members, zone, problems, offers.get(sh.getId()));
		}).toList();
		Map<UUID, Long> minutes = new java.util.HashMap<>();
		if (admin) {
			list.forEach(sh -> minutes.merge(sh.getUserId(), Duration.between(sh.getStartsAt(), sh.getEndsAt()).toMinutes(), Long::sum));
		}
		int drafts = admin ? (int) list.stream().filter(sh -> !sh.isPublished()).count() : 0;
		return new ScheduleView(start, end, zone.getId(), admin, people, views,
				open.openShifts(p, org, start, end, zone, members, c), open.trades(p, org, zone, members),
				admin ? coverage(org, start, end, zone, list, members, s) : List.of(), minutes, TcSupport.rules(s).weeklyOtMinutes(),
				admin ? auto.availabilityAll(org, members) : List.of(), drafts);
	}

	/** Per day: appointments booked, people on shift, people needed by the practice's rule, and assigned people with no shift. */
	private List<CoverageDay> coverage(UUID org, LocalDate start, LocalDate end, ZoneId zone, List<ScheduleShift> list,
			Map<UUID, Member> members, TcSettings s) {
		List<Appointment> appts = appointments.findByOrganizationIdAndStartsAtBetweenOrderByStartsAtAsc(org, TcSupport.startOf(start, zone),
				TcSupport.startOf(end.plusDays(1), zone).minusSeconds(1)).stream()
				.filter(a -> BOOKED.contains(a.getStatus()))
				.toList();
		Map<LocalDate, List<Appointment>> apptsByDay = appts.stream()
				.collect(java.util.stream.Collectors.groupingBy(a -> a.getStartsAt().atZone(zone).toLocalDate()));
		Map<LocalDate, java.util.Set<UUID>> onShift = new java.util.HashMap<>();
		list.forEach(sh -> onShift.computeIfAbsent(sh.getStartsAt().atZone(zone).toLocalDate(), d -> new java.util.HashSet<>()).add(sh.getUserId()));
		Integer per = s.getAppointmentsPerStaff();
		List<CoverageDay> out = new ArrayList<>();
		for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
			List<Appointment> day = apptsByDay.getOrDefault(d, List.of());
			java.util.Set<UUID> working = onShift.getOrDefault(d, java.util.Set.of());
			List<String> unscheduled = day.stream()
					.map(Appointment::getAssignedUserId)
					.filter(u -> u != null && members.containsKey(u) && !working.contains(u))
					.distinct()
					.map(u -> members.get(u).name())
					.toList();
			Integer needed = per == null || day.isEmpty() ? null : (int) Math.ceil(day.size() / (double) per);
			out.add(new CoverageDay(d, day.size(), working.size(), needed, unscheduled));
		}
		return out;
	}

	/**
	 * Published shifts that start between {@code from} and {@code to} (whole days in the practice zone). Drafts aren't
	 * real yet: punches, timesheets and late alerts ignore them.
	 */
	public List<ScheduleShift> between(UUID org, UUID user, LocalDate from, LocalDate to, ZoneId zone) {
		return all(org, user, from, to, zone).stream().filter(ScheduleShift::isPublished).toList();
	}

	/** Shifts including drafts (the manager's view). */
	private List<ScheduleShift> all(UUID org, UUID user, LocalDate from, LocalDate to, ZoneId zone) {
		Instant a = TcSupport.startOf(from, zone);
		Instant b = TcSupport.startOf(to.plusDays(1), zone);
		return user == null
				? shifts.findByOrganizationIdAndStartsAtGreaterThanEqualAndStartsAtLessThanOrderByStartsAtAsc(org, a, b)
				: shifts.findByOrganizationIdAndUserIdAndStartsAtGreaterThanEqualAndStartsAtLessThanOrderByStartsAtAsc(org, user, a, b);
	}

	public static ShiftView view(ScheduleShift sh, Map<UUID, Member> members, ZoneId zone) {
		Member m = members.get(sh.getUserId());
		return view(sh, m == null ? "Former member" : m.name(), zone);
	}

	public static ShiftView view(ScheduleShift sh, String name, ZoneId zone) {
		return view(sh, name, zone, List.of(), null);
	}

	private static ShiftView view(ScheduleShift sh, Map<UUID, Member> members, ZoneId zone, List<String> problems, UUID offerId) {
		Member m = members.get(sh.getUserId());
		return view(sh, m == null ? "Former member" : m.name(), zone, problems, offerId);
	}

	private static ShiftView view(ScheduleShift sh, String name, ZoneId zone, List<String> problems, UUID offerId) {
		return new ShiftView(sh.getId(), sh.getUserId(), name, sh.getStartsAt().atZone(zone).toLocalDate(), sh.getStartsAt(),
				sh.getEndsAt(), Duration.between(sh.getStartsAt(), sh.getEndsAt()).toMinutes(), sh.getNote(), sh.getStatus(),
				sh.getPatternId(), problems, offerId);
	}

	/* ── Changing ───────────────────────────────────────────────────── */

	@Transactional
	public ShiftView create(UserPrincipal p, ShiftRequest req) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		if (req.userId() == null) {
			throw ApiException.badRequest("Choose who the shift is for.");
		}
		Member m = support.member(org, req.userId());
		support.requireTracked(org, m.userId());
		ScheduleShift sh = new ScheduleShift();
		sh.setOrganizationId(org);
		sh.setUserId(m.userId());
		sh.setCreatedBy(p.userId());
		sh.setStatus(Boolean.TRUE.equals(req.draft()) ? ScheduleShift.DRAFT : ScheduleShift.PUBLISHED);
		apply(org, sh, req);
		shifts.save(sh);
		notifyChange(p, sh, "added");
		return view(sh, m.name(), TcSupport.zone(support.settings(org)));
	}

	@Transactional
	public ShiftView update(UserPrincipal p, UUID id, ShiftRequest req) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		ScheduleShift sh = load(org, id);
		if (req.userId() != null && !req.userId().equals(sh.getUserId())) {
			sh.setUserId(support.member(org, req.userId()).userId());
		}
		apply(org, sh, req);
		if (sh.getPatternId() != null) {
			sh.setEdited(true);
		}
		shifts.save(sh);
		open.shiftGone(org, sh.getId(), support.name(p.userId()));
		notifyChange(p, sh, "changed");
		return view(sh, support.name(sh.getUserId()), TcSupport.zone(support.settings(org)));
	}

	@Transactional
	public void delete(UserPrincipal p, UUID id) {
		support.requireAdmin(p);
		ScheduleShift sh = load(support.org(p), id);
		notifyChange(p, sh, "removed");
		open.shiftGone(sh.getOrganizationId(), sh.getId(), support.name(p.userId()));
		shifts.delete(sh);
	}

	/**
	 * Removes a person's scheduled shifts on days of approved time off, when the time off covers the
	 * shift ({@code minutesPerDay} at least the shift's length, less half an hour). Returns how many.
	 */
	@Transactional
	public int removeForTimeOff(UUID org, UUID user, LocalDate from, LocalDate to, long minutesPerDay) {
		TcSettings s = support.settings(org);
		ZoneId zone = TcSupport.zone(s);
		Instant now = Instant.now();
		int removed = 0;
		for (ScheduleShift sh : between(org, user, from, to, zone)) {
			LocalDate day = sh.getStartsAt().atZone(zone).toLocalDate();
			long len = Duration.between(sh.getStartsAt(), sh.getEndsAt()).toMinutes();
			if (day.isBefore(from) || day.isAfter(to) || minutesPerDay < len - 30) {
				continue;
			}
			if (s.isOpenShiftOnTimeOff() && sh.getStartsAt().isAfter(now)) {
				open.releaseForTimeOff(sh);
			} else {
				open.shiftGone(org, sh.getId(), OpenShiftService.SYSTEM);
			}
			shifts.delete(sh);
			removed++;
		}
		return removed;
	}

	/** Copies every shift of one week to another week (skipping any that would overlap). Returns how many were copied. */
	@Transactional
	public int copyWeek(UserPrincipal p, CopyWeekRequest req) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		if (req.fromWeekStart() == null || req.toWeekStart() == null) {
			throw ApiException.badRequest("Choose the week to copy and the week to copy it to.");
		}
		long shiftDays = ChronoUnit.DAYS.between(req.fromWeekStart(), req.toWeekStart());
		if (shiftDays == 0) {
			throw ApiException.badRequest("Choose a different week to copy to.");
		}
		ZoneId zone = TcSupport.zone(support.settings(org));
		int copied = 0;
		for (ScheduleShift src : all(org, null, req.fromWeekStart(), req.fromWeekStart().plusDays(6), zone)) {
			// Move by calendar days in the practice zone, so 9:00 stays 9:00 across daylight saving.
			ZonedDateTime s = src.getStartsAt().atZone(zone).plusDays(shiftDays);
			ZonedDateTime e = src.getEndsAt().atZone(zone).plusDays(shiftDays);
			if (!shifts.overlapping(org, src.getUserId(), s.toInstant(), e.toInstant()).isEmpty()) {
				continue;
			}
			ScheduleShift sh = new ScheduleShift();
			sh.setOrganizationId(org);
			sh.setUserId(src.getUserId());
			sh.setStartsAt(s.toInstant());
			sh.setEndsAt(e.toInstant());
			sh.setNote(src.getNote());
			sh.setStatus(src.getStatus());
			sh.setCreatedBy(p.userId());
			shifts.save(sh);
			copied++;
		}
		return copied;
	}

	private void apply(UUID org, ScheduleShift sh, ShiftRequest req) {
		Instant start = req.startsAt() == null ? sh.getStartsAt() : req.startsAt().truncatedTo(ChronoUnit.MINUTES);
		Instant end = req.endsAt() == null ? sh.getEndsAt() : req.endsAt().truncatedTo(ChronoUnit.MINUTES);
		if (start == null || end == null) {
			throw ApiException.badRequest("Enter the start and end time.");
		}
		if (!end.isAfter(start)) {
			throw ApiException.badRequest("The shift must end after it starts.");
		}
		if (Duration.between(start, end).compareTo(MAX_SHIFT) > 0) {
			throw ApiException.badRequest("A shift can't be longer than 24 hours.");
		}
		boolean clash = shifts.overlapping(org, sh.getUserId(), start, end).stream()
				.anyMatch(o -> !o.getId().equals(sh.getId()));
		if (clash) {
			throw ApiException.conflict("That overlaps another scheduled shift for the same person.");
		}
		sh.setStartsAt(start);
		sh.setEndsAt(end);
		if (req.note() != null) {
			sh.setNote(TcSupport.clean(req.note(), 500));
		}
	}

	private ScheduleShift load(UUID org, UUID id) {
		return shifts.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Scheduled shift not found."));
	}

	/** Tells the person when a shift in the next two weeks is added, changed or removed. */
	private void notifyChange(UserPrincipal p, ScheduleShift sh, String what) {
		if (!sh.isPublished() || sh.getUserId().equals(p.userId()) || sh.getEndsAt().isBefore(Instant.now())
				|| sh.getStartsAt().isAfter(Instant.now().plus(14, ChronoUnit.DAYS))) {
			return;
		}
		UUID org = support.org(p);
		ZoneId zone = TcSupport.zone(support.settings(org));
		String when = TimeText.span(sh.getStartsAt(), sh.getEndsAt(), zone);
		alerts.notify(org, sh.getUserId(), new AlertService.Alert("SCHEDULE", "Your schedule " + what,
				support.name(p.userId()) + " " + what + " your shift: " + when + ".", "/app/timeclock"));
	}

	/** Shifts for the late check: anything that started in [from, to) in any practice. */
	public List<ScheduleShift> startedBetween(Instant from, Instant to) {
		return new ArrayList<>(shifts.findByStartsAtGreaterThanEqualAndStartsAtLessThan(from, to).stream()
				.filter(ScheduleShift::isPublished).toList());
	}
}
