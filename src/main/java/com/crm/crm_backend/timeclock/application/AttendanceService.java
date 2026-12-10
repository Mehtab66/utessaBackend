package com.crm.crm_backend.timeclock.application;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.AttendanceDtos.AttendanceRulesRequest;
import com.crm.crm_backend.timeclock.api.dto.AttendanceDtos.AttendanceRulesView;
import com.crm.crm_backend.timeclock.api.dto.AttendanceDtos.EventView;
import com.crm.crm_backend.timeclock.api.dto.AttendanceDtos.ExcuseRequest;
import com.crm.crm_backend.timeclock.api.dto.AttendanceDtos.ManualRequest;
import com.crm.crm_backend.timeclock.api.dto.AttendanceDtos.NoticeView;
import com.crm.crm_backend.timeclock.api.dto.AttendanceDtos.PersonView;
import com.crm.crm_backend.timeclock.api.dto.AttendanceDtos.TeamRow;
import com.crm.crm_backend.timeclock.api.dto.AttendanceDtos.TeamView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.Member;
import com.crm.crm_backend.timeclock.domain.AttendanceEvent;
import com.crm.crm_backend.timeclock.domain.AttendanceNotice;
import com.crm.crm_backend.timeclock.domain.AttendanceStep;
import com.crm.crm_backend.timeclock.domain.ScheduleShift;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.domain.TimeEntry;
import com.crm.crm_backend.timeclock.infrastructure.AttendanceEventRepository;
import com.crm.crm_backend.timeclock.infrastructure.AttendanceNoticeRepository;
import com.crm.crm_backend.timeclock.infrastructure.TcSettingsRepository;
import com.crm.crm_backend.timeclock.infrastructure.TimeEntryRepository;

/**
 * Attendance points that keep themselves:
 * <ul>
 * <li>after each published shift ends, a late clock-in, an early leave or a no-show adds points (approved time
 * off and holidays never do), and so does a missed clock-out;</li>
 * <li>if the time is corrected later (a fix, a manager's edit, time off approved after), the point is excused
 * automatically;</li>
 * <li>points stop counting after a set number of days, and a clean stretch earns points back;</li>
 * <li>reaching a step (coaching, written warning, ...) is recorded and alerts the manager and the person.</li>
 * </ul>
 */
@Service
public class AttendanceService {

	static final String SYSTEM = "Automatic";
	/** Days looked back on every run, so late corrections are picked up. */
	static final int LOOK_BACK_DAYS = 3;
	/** A shift is checked this long after it ends (people finishing their clock-out). */
	static final Duration SETTLE = Duration.ofMinutes(30);
	private static final Set<String> AUTO = Set.of(AttendanceEvent.LATE, AttendanceEvent.LEFT_EARLY, AttendanceEvent.NO_SHOW,
			AttendanceEvent.MISSED_PUNCH);
	private static final Map<String, String> WHAT = Map.of(AttendanceEvent.LATE, "Late", AttendanceEvent.LEFT_EARLY, "Left early",
			AttendanceEvent.NO_SHOW, "No-show", AttendanceEvent.MISSED_PUNCH, "Missed clock-out", AttendanceEvent.MANUAL,
			"Added by a manager", AttendanceEvent.EARN_BACK, "Earned back");

	private final AttendanceEventRepository events;
	private final AttendanceNoticeRepository notices;
	private final TimeEntryRepository entries;
	private final TcSettingsRepository settingsRepo;
	private final ScheduleService schedule;
	private final TcSupport support;
	private final AlertService alerts;

	public AttendanceService(AttendanceEventRepository events, AttendanceNoticeRepository notices, TimeEntryRepository entries,
			TcSettingsRepository settingsRepo, ScheduleService schedule, TcSupport support, AlertService alerts) {
		this.events = events;
		this.notices = notices;
		this.entries = entries;
		this.settingsRepo = settingsRepo;
		this.schedule = schedule;
		this.support = support;
		this.alerts = alerts;
	}

	/* ── The automatic run ──────────────────────────────────────────── */

	/** Checks recent shifts, earns points back and updates steps. Returns how many new points were added. */
	@Transactional
	public int run(UUID org, Instant now) {
		TcSettings s = support.settings(org);
		if (!s.isAttendanceEnabled()) {
			return 0;
		}
		int added = scan(org, s, now);
		LocalDate today = now.atZone(TcSupport.zone(s)).toLocalDate();
		earnBack(org, s, today);
		Map<UUID, List<AttendanceEvent>> byUser = recent(org, s, today);
		Set<UUID> people = new HashSet<>(byUser.keySet());
		notices.findByOrganizationIdOrderByCreatedAtDesc(org).stream().filter(n -> n.getClearedAt() == null)
				.forEach(n -> people.add(n.getUserId()));
		for (UUID user : people) {
			steps(org, s, user, points(byUser.getOrDefault(user, List.of()), today, s), now);
		}
		return added;
	}

	/** Adds the points the last few days earned, and excuses the ones the time no longer supports. */
	int scan(UUID org, TcSettings s, Instant now) {
		ZoneId zone = TcSupport.zone(s);
		LocalDate today = now.atZone(zone).toLocalDate();
		LocalDate from = today.minusDays(LOOK_BACK_DAYS);
		if (s.getAttendanceSince() != null && s.getAttendanceSince().isAfter(from)) {
			from = s.getAttendanceSince();
		}
		if (from.isAfter(today)) {
			return 0;
		}
		final LocalDate start = from;
		Map<UUID, List<TimeEntry>> punches = entries.findByOrganizationIdAndClockInGreaterThanEqualAndClockInLessThanOrderByClockInAsc(org,
				TcSupport.startOf(start.minusDays(1), zone), TcSupport.startOf(today.plusDays(1), zone)).stream()
				.collect(Collectors.groupingBy(TimeEntry::getUserId));
		Map<UUID, Map<LocalDate, TcSupport.DayOff>> off = support.timeOffAll(org, start, today);
		Set<UUID> members = support.members(org).keySet();
		long grace = Math.max(0, s.getLateGraceMinutes());

		Map<String, AttendanceEvent> expected = new LinkedHashMap<>();
		for (ScheduleShift sh : schedule.between(org, null, start, today, zone)) {
			LocalDate day = sh.getStartsAt().atZone(zone).toLocalDate();
			if (day.isBefore(start) || day.isAfter(today) || sh.getEndsAt().plus(SETTLE).isAfter(now)
					|| !members.contains(sh.getUserId())) {
				continue;
			}
			if (off.getOrDefault(sh.getUserId(), Map.of()).containsKey(day)) {
				continue; // approved time off or a paid holiday
			}
			Instant windowStart = sh.getStartsAt().minus(Duration.ofHours(2));
			List<TimeEntry> worked = punches.getOrDefault(sh.getUserId(), List.of()).stream()
					.filter(e -> e.getClockIn().isBefore(sh.getEndsAt()) && (e.isOpen() ? now : e.getClockOut()).isAfter(windowStart))
					.toList();
			if (worked.isEmpty()) {
				add(expected, s.getNoShowPoints(), proto(org, sh.getUserId(), day, AttendanceEvent.NO_SHOW, s.getNoShowPoints(), null,
						"NS:" + sh.getId(), "No clock-in for the " + TimeText.span(sh.getStartsAt(), sh.getEndsAt(), zone) + " shift", sh, null));
				continue;
			}
			Instant firstIn = worked.stream().map(TimeEntry::getClockIn).min(Comparator.naturalOrder()).orElseThrow();
			long late = Duration.between(sh.getStartsAt(), firstIn).toMinutes();
			if (late > grace) {
				add(expected, s.getLatePoints(), proto(org, sh.getUserId(), day, AttendanceEvent.LATE, s.getLatePoints(), (int) late,
						"LATE:" + sh.getId(), "Clocked in " + late + " min late (shift started " + TimeText.time(sh.getStartsAt(), zone) + ")",
						sh, null));
			}
			if (worked.stream().noneMatch(TimeEntry::isOpen)) {
				TimeEntry lastOut = worked.stream().max(Comparator.comparing(TimeEntry::getClockOut)).orElseThrow();
				long early = Duration.between(lastOut.getClockOut(), sh.getEndsAt()).toMinutes();
				if (early > grace && !lastOut.isAutoClosed()) {
					add(expected, s.getLeftEarlyPoints(), proto(org, sh.getUserId(), day, AttendanceEvent.LEFT_EARLY, s.getLeftEarlyPoints(),
							(int) early, "EARLY:" + sh.getId(),
							"Clocked out " + early + " min early (shift ended " + TimeText.time(sh.getEndsAt(), zone) + ")", sh, null));
				}
			}
		}
		punches.values().stream().flatMap(List::stream)
				.filter(e -> e.isAutoClosed() && members.contains(e.getUserId()))
				.forEach(e -> {
					LocalDate day = e.getClockIn().atZone(zone).toLocalDate();
					if (!day.isBefore(start) && !day.isAfter(today)) {
						add(expected, s.getMissedPunchPoints(), proto(org, e.getUserId(), day, AttendanceEvent.MISSED_PUNCH,
								s.getMissedPunchPoints(), null, "MP:" + e.getId(), "No clock-out; closed automatically", null, e));
					}
				});

		int added = 0;
		for (AttendanceEvent ev : expected.values()) {
			if (events.existsByOrganizationIdAndRefKey(org, ev.getRefKey())) {
				continue;
			}
			try {
				events.saveAndFlush(ev);
				added++;
			} catch (DataIntegrityViolationException ex) {
				// another run added it first
			}
		}
		// The time was corrected since (a fix, an edit, time off approved later): excuse the point.
		for (AttendanceEvent ev : events.findByOrganizationIdAndAutomaticTrueAndOccurredOnBetween(org, start, today)) {
			if (!ev.isExcused() && AUTO.contains(ev.getKind()) && !expected.containsKey(ev.getRefKey())) {
				ev.setExcused(true);
				ev.setExcusedByName(SYSTEM);
				ev.setExcusedAt(now);
				ev.setExcuseNote("The time was corrected");
				events.save(ev);
			}
		}
		return added;
	}

	private static void add(Map<String, AttendanceEvent> expected, BigDecimal points, AttendanceEvent ev) {
		if (points != null && points.signum() > 0) {
			expected.put(ev.getRefKey(), ev);
		}
	}

	private static AttendanceEvent proto(UUID org, UUID user, LocalDate day, String kind, BigDecimal points, Integer minutes, String ref,
			String note, ScheduleShift sh, TimeEntry e) {
		AttendanceEvent ev = new AttendanceEvent();
		ev.setOrganizationId(org);
		ev.setUserId(user);
		ev.setOccurredOn(day);
		ev.setKind(kind);
		ev.setPoints(points);
		ev.setMinutes(minutes);
		ev.setRefKey(ref);
		ev.setNote(note);
		ev.setShiftId(sh == null ? null : sh.getId());
		ev.setEntryId(e == null ? null : e.getId());
		ev.setAutomatic(true);
		ev.setCreatedByName(SYSTEM);
		return ev;
	}

	/** A clean stretch gives points back: once per {@code earnBackDays} with no new point. */
	void earnBack(UUID org, TcSettings s, LocalDate today) {
		Integer days = s.getEarnBackDays();
		if (days == null || days <= 0 || s.getEarnBackPoints() == null || s.getEarnBackPoints().signum() <= 0) {
			return;
		}
		for (Map.Entry<UUID, List<AttendanceEvent>> e : recent(org, s, today).entrySet()) {
			BigDecimal points = points(e.getValue(), today, s);
			if (points.signum() <= 0) {
				continue;
			}
			LocalDate since = e.getValue().stream().filter(ev -> !ev.isExcused())
					.map(AttendanceEvent::getOccurredOn).max(Comparator.naturalOrder()).orElse(null);
			if (since == null || today.isBefore(since.plusDays(days))) {
				continue;
			}
			AttendanceEvent ev = new AttendanceEvent();
			ev.setOrganizationId(org);
			ev.setUserId(e.getKey());
			ev.setOccurredOn(today);
			ev.setKind(AttendanceEvent.EARN_BACK);
			ev.setPoints(s.getEarnBackPoints().min(points).negate());
			ev.setRefKey("EB:" + e.getKey() + ":" + today);
			ev.setNote(days + " days with no new points");
			ev.setAutomatic(true);
			ev.setCreatedByName(SYSTEM);
			if (!events.existsByOrganizationIdAndRefKey(org, ev.getRefKey())) {
				events.saveAndFlush(ev);
			}
		}
	}

	/** Records newly reached steps (alerting once, for the highest one) and clears steps they've dropped below. */
	void steps(UUID org, TcSettings s, UUID user, BigDecimal points, Instant now) {
		List<AttendanceNotice> mine = notices.findByOrganizationIdAndUserIdOrderByCreatedAtDesc(org, user);
		for (AttendanceNotice n : mine) {
			if (n.getClearedAt() == null && points.compareTo(n.getStepPoints()) < 0) {
				n.setClearedAt(now);
				notices.save(n);
			}
		}
		AttendanceNotice highest = null;
		for (AttendanceStep step : sorted(s.getAttendanceSteps())) {
			if (points.compareTo(step.points()) < 0) {
				break;
			}
			boolean open = mine.stream().anyMatch(n -> n.getClearedAt() == null && n.getStepPoints().compareTo(step.points()) == 0);
			if (open) {
				continue;
			}
			AttendanceNotice n = new AttendanceNotice();
			n.setOrganizationId(org);
			n.setUserId(user);
			n.setStepPoints(step.points());
			n.setLabel(step.label());
			n.setPointsAt(points);
			notices.save(n);
			highest = n;
		}
		if (highest == null) {
			return;
		}
		String name = support.name(user);
		String pts = plain(points);
		alerts.notifyManagers(org, user, new AlertService.Alert("ATTENDANCE_STEP", name + " reached: " + highest.getLabel(),
				name + " has " + pts + " attendance points. Your attendance rules say " + plain(highest.getStepPoints())
						+ " points means: " + highest.getLabel() + ".",
				"/app/timeclock/attendance/team?user=" + user));
		if (s.isAttendanceTellStaff()) {
			alerts.notify(org, user, new AlertService.Alert("ATTENDANCE_STEP", "Your attendance points: " + pts,
					"You've reached " + plain(highest.getStepPoints()) + " points (" + highest.getLabel()
							+ "). Points fall off after " + s.getPointsExpireDays() + " days. Please open your attendance page.",
					"/app/timeclock/attendance"));
		}
	}

	/* ── Reading ────────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public PersonView person(UserPrincipal p, UUID userIdParam) {
		support.requireUseOrAdmin(p);
		UUID org = support.org(p);
		UUID user = userIdParam == null ? p.userId() : userIdParam;
		boolean admin = support.isAdmin(p);
		if (!user.equals(p.userId())) {
			support.requireAdmin(p);
		}
		TcSettings s = support.settings(org);
		LocalDate today = LocalDate.now(TcSupport.zone(s));
		String name = support.member(org, user).name();
		List<AttendanceEvent> list = events.findByOrganizationIdAndUserIdAndOccurredOnGreaterThanEqualOrderByOccurredOnDesc(org, user,
				today.minusDays(365));
		BigDecimal points = points(list, today, s);
		List<AttendanceStep> steps = sorted(s.getAttendanceSteps());
		String current = null;
		AttendanceStep next = null;
		for (AttendanceStep st : steps) {
			if (points.compareTo(st.points()) >= 0) {
				current = st.label();
			} else {
				next = st;
				break;
			}
		}
		LocalDate earnBackOn = null;
		if (points.signum() > 0 && s.getEarnBackDays() != null && s.getEarnBackDays() > 0) {
			earnBackOn = list.stream().filter(ev -> !ev.isExcused()).map(AttendanceEvent::getOccurredOn).max(Comparator.naturalOrder())
					.map(d -> d.plusDays(s.getEarnBackDays())).orElse(null);
		}
		boolean canManage = admin && (!user.equals(p.userId()) || "OWNER".equalsIgnoreCase(p.role()));
		List<NoticeView> noticeViews = notices.findByOrganizationIdAndUserIdOrderByCreatedAtDesc(org, user).stream()
				.map(n -> noticeView(n, name, user.equals(p.userId()))).toList();
		return new PersonView(user, name, s.isAttendanceEnabled(), points, current, next, earnBackOn,
				list.stream().map(ev -> view(ev, name, today, s, canManage)).toList(), noticeViews, steps, s.getPointsExpireDays(),
				canManage);
	}

	@Transactional(readOnly = true)
	public TeamView team(UserPrincipal p) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		TcSettings s = support.settings(org);
		LocalDate today = LocalDate.now(TcSupport.zone(s));
		Map<UUID, List<AttendanceEvent>> byUser = recent(org, s, today);
		Set<UUID> unacknowledged = notices.findByOrganizationIdOrderByCreatedAtDesc(org).stream()
				.filter(n -> n.getClearedAt() == null && n.getAcknowledgedAt() == null).map(AttendanceNotice::getUserId)
				.collect(Collectors.toSet());
		List<AttendanceStep> steps = sorted(s.getAttendanceSteps());
		Map<UUID, Member> members = support.members(org);
		List<TeamRow> rows = new ArrayList<>();
		for (Member m : members.values()) {
			List<AttendanceEvent> list = byUser.getOrDefault(m.userId(), List.of()).stream()
					.filter(ev -> ev.counts(today, s.getPointsExpireDays())).toList();
			BigDecimal points = points(list, today, s);
			String current = null;
			for (AttendanceStep st : steps) {
				if (points.compareTo(st.points()) >= 0) {
					current = st.label();
				}
			}
			rows.add(new TeamRow(m.userId(), m.name(), m.roleName(), points, current, count(list, AttendanceEvent.LATE),
					count(list, AttendanceEvent.LEFT_EARLY), count(list, AttendanceEvent.NO_SHOW), count(list, AttendanceEvent.MISSED_PUNCH),
					list.stream().filter(ev -> ev.getPoints().signum() > 0).map(AttendanceEvent::getOccurredOn).max(Comparator.naturalOrder())
							.orElse(null),
					unacknowledged.contains(m.userId())));
		}
		rows.sort(Comparator.comparing(TeamRow::points).reversed().thenComparing(TeamRow::name));
		boolean owner = "OWNER".equalsIgnoreCase(p.role());
		List<EventView> recent = events.findByOrganizationIdAndOccurredOnGreaterThanEqualOrderByOccurredOnDesc(org, today.minusDays(14))
				.stream().filter(ev -> members.containsKey(ev.getUserId()))
				.map(ev -> view(ev, members.get(ev.getUserId()).name(), today, s, owner || !ev.getUserId().equals(p.userId())))
				.toList();
		return new TeamView(s.isAttendanceEnabled(), steps, s.getPointsExpireDays(), rows, recent);
	}

	/* ── Managers ───────────────────────────────────────────────────── */

	@Transactional
	public EventView addManual(UserPrincipal p, ManualRequest req) {
		UUID org = support.org(p);
		if (req.userId() == null) {
			throw ApiException.badRequest("Choose who the points are for.");
		}
		support.requireMayDecideFor(p, req.userId());
		String name = support.member(org, req.userId()).name();
		TcSettings s = support.settings(org);
		LocalDate today = LocalDate.now(TcSupport.zone(s));
		LocalDate day = req.date() == null ? today : req.date();
		if (day.isAfter(today)) {
			throw ApiException.badRequest("The date can't be in the future.");
		}
		if (req.points() == null || req.points().signum() == 0 || req.points().abs().compareTo(BigDecimal.TEN) > 0) {
			throw ApiException.badRequest("Points must be between -10 and 10, and not 0.");
		}
		String note = TcSupport.clean(req.note(), 1000);
		if (note == null) {
			throw ApiException.badRequest("Say what happened. It is kept on their record.");
		}
		AttendanceEvent ev = new AttendanceEvent();
		ev.setOrganizationId(org);
		ev.setUserId(req.userId());
		ev.setOccurredOn(day);
		ev.setKind(AttendanceEvent.MANUAL);
		ev.setPoints(req.points());
		ev.setNote(note);
		ev.setAutomatic(false);
		ev.setCreatedByName(support.name(p.userId()));
		events.saveAndFlush(ev);
		refreshSteps(org, s, req.userId(), today);
		return view(ev, name, today, s, true);
	}

	@Transactional
	public EventView excuse(UserPrincipal p, UUID id, ExcuseRequest req) {
		UUID org = support.org(p);
		AttendanceEvent ev = events.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Point not found."));
		support.requireMayDecideFor(p, ev.getUserId());
		if (ev.isExcused()) {
			throw ApiException.conflict("This point is already excused.");
		}
		String note = req == null ? null : TcSupport.clean(req.note(), 1000);
		if (note == null) {
			throw ApiException.badRequest("Say why it is excused. It is kept on their record.");
		}
		ev.setExcused(true);
		ev.setExcusedBy(p.userId());
		ev.setExcusedByName(support.name(p.userId()));
		ev.setExcusedAt(Instant.now());
		ev.setExcuseNote(note);
		events.saveAndFlush(ev);
		TcSettings s = support.settings(org);
		LocalDate today = LocalDate.now(TcSupport.zone(s));
		refreshSteps(org, s, ev.getUserId(), today);
		alerts.notify(org, ev.getUserId(), new AlertService.Alert("ATTENDANCE_EXCUSED", "An attendance point was excused",
				support.name(p.userId()) + " excused your " + WHAT.getOrDefault(ev.getKind(), "point").toLowerCase() + " on "
						+ ev.getOccurredOn() + ": " + note,
				"/app/timeclock/attendance"));
		return view(ev, support.name(ev.getUserId()), today, s, true);
	}

	@Transactional
	public NoticeView acknowledge(UserPrincipal p, UUID id) {
		UUID org = support.org(p);
		AttendanceNotice n = notices.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Notice not found."));
		if (!n.getUserId().equals(p.userId())) {
			throw ApiException.forbidden("Only the person it is about can acknowledge it.");
		}
		if (n.getAcknowledgedAt() == null) {
			n.setAcknowledgedAt(Instant.now());
			notices.save(n);
		}
		return noticeView(n, support.name(n.getUserId()), true);
	}

	private void refreshSteps(UUID org, TcSettings s, UUID user, LocalDate today) {
		List<AttendanceEvent> list = events.findByOrganizationIdAndUserIdAndOccurredOnGreaterThanEqualOrderByOccurredOnDesc(org, user,
				today.minusDays(s.getPointsExpireDays()));
		steps(org, s, user, points(list, today, s), Instant.now());
	}

	/* ── Rules ──────────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public AttendanceRulesView rules(UserPrincipal p) {
		support.requireAdmin(p);
		return rulesView(support.settings(support.org(p)));
	}

	@Transactional
	public AttendanceRulesView saveRules(UserPrincipal p, AttendanceRulesRequest r) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		TcSettings s = support.settings(org);
		LocalDate today = LocalDate.now(TcSupport.zone(s));
		if (r.enabled() != null) {
			if (r.enabled() && !s.isAttendanceEnabled()) {
				s.setAttendanceSince(today); // turning it on: no points for the time it was off
			}
			s.setAttendanceEnabled(r.enabled());
		}
		if (s.getAttendanceSince() == null) {
			s.setAttendanceSince(today);
		}
		s.setLatePoints(pts(r.latePoints(), s.getLatePoints()));
		s.setLeftEarlyPoints(pts(r.leftEarlyPoints(), s.getLeftEarlyPoints()));
		s.setNoShowPoints(pts(r.noShowPoints(), s.getNoShowPoints()));
		s.setMissedPunchPoints(pts(r.missedPunchPoints(), s.getMissedPunchPoints()));
		if (r.pointsExpireDays() != null) {
			if (r.pointsExpireDays() < 7 || r.pointsExpireDays() > 730) {
				throw ApiException.badRequest("Points must fall off after 7 to 730 days.");
			}
			s.setPointsExpireDays(r.pointsExpireDays());
		}
		if (r.earnBackDays() != null && (r.earnBackDays() < 0 || r.earnBackDays() > 365)) {
			throw ApiException.badRequest("Earning points back needs 1 to 365 clean days.");
		}
		if (r.earnBackDays() != null) {
			s.setEarnBackDays(r.earnBackDays() == 0 ? null : r.earnBackDays()); // 0 = off; left out = unchanged
		}
		s.setEarnBackPoints(pts(r.earnBackPoints(), s.getEarnBackPoints()));
		if (r.tellStaff() != null) {
			s.setAttendanceTellStaff(r.tellStaff());
		}
		if (r.steps() != null) {
			List<AttendanceStep> clean = new ArrayList<>();
			Set<BigDecimal> seen = new HashSet<>();
			for (AttendanceStep st : r.steps()) {
				String label = TcSupport.clean(st == null ? null : st.label(), 100);
				if (st == null || st.points() == null || label == null) {
					throw ApiException.badRequest("Every step needs points and a name.");
				}
				if (st.points().signum() <= 0 || st.points().compareTo(BigDecimal.valueOf(100)) > 0) {
					throw ApiException.badRequest("Step points must be between 0 and 100.");
				}
				if (!seen.add(st.points().stripTrailingZeros())) {
					throw ApiException.badRequest("Two steps have the same points.");
				}
				clean.add(new AttendanceStep(st.points(), label));
			}
			if (clean.size() > 8) {
				throw ApiException.badRequest("Use at most 8 steps.");
			}
			s.setAttendanceSteps(new ArrayList<>(sorted(clean)));
		}
		settingsRepo.save(s);
		return rulesView(s);
	}

	private static BigDecimal pts(BigDecimal v, BigDecimal current) {
		if (v == null) {
			return current;
		}
		if (v.signum() < 0 || v.compareTo(BigDecimal.TEN) > 0) {
			throw ApiException.badRequest("Points must be 0 to 10 (0 = don't count it).");
		}
		return v;
	}

	private static AttendanceRulesView rulesView(TcSettings s) {
		return new AttendanceRulesView(s.isAttendanceEnabled(), s.getAttendanceSince(), s.getLateGraceMinutes(), s.getLatePoints(),
				s.getLeftEarlyPoints(), s.getNoShowPoints(), s.getMissedPunchPoints(), s.getPointsExpireDays(), s.getEarnBackDays(),
				s.getEarnBackPoints(), s.isAttendanceTellStaff(), sorted(s.getAttendanceSteps()));
	}

	/* ── Helpers ────────────────────────────────────────────────────── */

	/** Events per person that can still count (inside the expiry window). */
	private Map<UUID, List<AttendanceEvent>> recent(UUID org, TcSettings s, LocalDate today) {
		return events.findByOrganizationIdAndOccurredOnGreaterThanEqualOrderByOccurredOnDesc(org,
				today.minusDays(s.getPointsExpireDays() - 1L)).stream()
				.collect(Collectors.groupingBy(AttendanceEvent::getUserId, HashMap::new, Collectors.toList()));
	}

	/** Points that count today (never below 0). */
	static BigDecimal points(List<AttendanceEvent> list, LocalDate today, TcSettings s) {
		BigDecimal sum = list.stream().filter(ev -> ev.counts(today, s.getPointsExpireDays())).map(AttendanceEvent::getPoints)
				.reduce(BigDecimal.ZERO, BigDecimal::add);
		return sum.signum() <= 0 ? BigDecimal.ZERO : sum.stripTrailingZeros();
	}

	private static List<AttendanceStep> sorted(List<AttendanceStep> steps) {
		return (steps == null ? List.<AttendanceStep>of() : steps).stream().filter(Objects::nonNull)
				.sorted(Comparator.comparing(AttendanceStep::points)).toList();
	}

	private static int count(List<AttendanceEvent> list, String kind) {
		return (int) list.stream().filter(ev -> kind.equals(ev.getKind())).count();
	}

	private static String plain(BigDecimal v) {
		return v.stripTrailingZeros().toPlainString();
	}

	private static EventView view(AttendanceEvent ev, String name, LocalDate today, TcSettings s, boolean canManage) {
		boolean counts = ev.counts(today, s.getPointsExpireDays());
		return new EventView(ev.getId(), ev.getUserId(), name, ev.getOccurredOn(), ev.getKind(), ev.getPoints(), ev.getMinutes(),
				ev.getNote(), ev.isAutomatic(), ev.getCreatedByName(), ev.isExcused(), ev.getExcusedByName(), ev.getExcusedAt(),
				ev.getExcuseNote(), counts, ev.getOccurredOn().plusDays(s.getPointsExpireDays()),
				canManage && !ev.isExcused() && ev.getPoints().signum() > 0);
	}

	private static NoticeView noticeView(AttendanceNotice n, String name, boolean mine) {
		return new NoticeView(n.getId(), n.getUserId(), name, n.getStepPoints(), n.getLabel(), n.getPointsAt(), n.getCreatedAt(),
				n.getClearedAt(), n.getAcknowledgedAt(), mine && n.getAcknowledgedAt() == null);
	}
}
