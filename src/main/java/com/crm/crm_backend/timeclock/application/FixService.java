package com.crm.crm_backend.timeclock.application;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.FixDecision;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.FixRequest;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.FixView;
import com.crm.crm_backend.timeclock.domain.EntryFix;
import com.crm.crm_backend.timeclock.domain.ScheduleShift;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.domain.TimeEntry;
import com.crm.crm_backend.timeclock.infrastructure.EntryFixRepository;
import com.crm.crm_backend.timeclock.infrastructure.TimeEntryRepository;

/**
 * Staff ask for a shift to be fixed (or a missing one added) instead of editing their own time.
 * A request that simply matches the published schedule (a forgotten clock-out, or a whole shift
 * that was never punched) is applied automatically; anything else waits for a manager.
 */
@Service
public class FixService {

	static final String SYSTEM = "Automatic";
	/** How close to the scheduled times a request must be to be applied automatically. */
	static final Duration MATCH = Duration.ofMinutes(15);

	private final EntryFixRepository fixes;
	private final TimeEntryRepository entries;
	private final TcSupport support;
	private final EntryAuditor auditor;
	private final AlertService alerts;
	private final ScheduleService schedule;

	public FixService(EntryFixRepository fixes, TimeEntryRepository entries, TcSupport support, EntryAuditor auditor,
			AlertService alerts, ScheduleService schedule) {
		this.fixes = fixes;
		this.entries = entries;
		this.support = support;
		this.auditor = auditor;
		this.alerts = alerts;
		this.schedule = schedule;
	}

	/* ── Staff ──────────────────────────────────────────────────────── */

	@Transactional
	public FixView request(UserPrincipal p, FixRequest req) {
		support.requireUseOrAdmin(p);
		UUID org = support.org(p);
		UUID user = p.userId();
		TcSettings s = support.settings(org);
		ZoneId zone = TcSupport.zone(s);
		String reason = TcSupport.clean(req.reason(), 1000);
		if (reason == null) {
			throw ApiException.badRequest("Say what happened, so your manager knows.");
		}
		if (req.clockIn() == null || req.clockOut() == null) {
			throw ApiException.badRequest("Enter both the clock-in and clock-out time.");
		}
		Instant in = req.clockIn().truncatedTo(ChronoUnit.MINUTES);
		Instant out = req.clockOut().truncatedTo(ChronoUnit.MINUTES);
		TimeEntry e = null;
		int paid = 0;
		if (req.entryId() != null) {
			e = entries.findByIdAndOrganizationId(req.entryId(), org).orElseThrow(() -> ApiException.notFound("Shift not found."));
			if (!e.getUserId().equals(user)) {
				throw ApiException.forbidden("You can only ask to fix your own shifts.");
			}
			if (e.isOpen()) {
				throw ApiException.badRequest("Clock out first. Then ask to fix the times.");
			}
			if (fixes.existsByOrganizationIdAndEntryIdAndStatus(org, e.getId(), EntryFix.PENDING)) {
				throw ApiException.conflict("You already asked to fix this shift. Wait for that answer first.");
			}
			paid = e.getPaidBreakMinutes();
			support.requireEditable(org, user, e.getClockIn().atZone(zone).toLocalDate(), true);
		}
		int breaks = EntryService.validate(in, out, req.breakMinutes(), paid);
		support.requireEditable(org, user, in.atZone(zone).toLocalDate(), true);
		requireNoOverlap(org, user, in, out, e == null ? null : e.getId());

		EntryFix f = new EntryFix();
		f.setOrganizationId(org);
		f.setUserId(user);
		f.setEntryId(e == null ? null : e.getId());
		f.setClockIn(in);
		f.setClockOut(out);
		f.setBreakMinutes(breaks);
		f.setReason(reason);
		f.setStatus(EntryFix.PENDING);
		fixes.saveAndFlush(f);

		String name = support.name(user);
		String what = (e == null ? "add a missing shift " : "fix a shift to ") + TimeText.span(in, out, zone);
		if (s.isAutoApplyFixes() && matchesSchedule(org, user, e, in, out, zone)) {
			apply(f, null, s);
			f.setDecisionNote("Matches the schedule");
			alerts.notify(org, user, new AlertService.Alert("FIX_APPLIED", "Your time was fixed",
					"Your request to " + what + " matched your schedule, so it was applied right away.",
					"/app/timeclock/timesheet"));
		} else {
			alerts.notifyManagers(org, user, new AlertService.Alert("FIX_REQUESTED", name + " asked to fix their time",
					name + " asked to " + what + ". Reason: " + reason,
					"/app/timeclock/approvals?period=" + TcSupport.period(s, in.atZone(zone).toLocalDate()).start()));
		}
		return view(f, name, EntryFix.PENDING.equals(f.getStatus()) ? e : null, true, false, zone);
	}

	@Transactional
	public FixView cancel(UserPrincipal p, UUID id) {
		UUID org = support.org(p);
		EntryFix f = load(org, id);
		if (!f.getUserId().equals(p.userId())) {
			throw ApiException.forbidden("You can only cancel your own requests.");
		}
		if (!EntryFix.PENDING.equals(f.getStatus())) {
			throw ApiException.conflict("This request was already answered.");
		}
		f.setStatus(EntryFix.CANCELLED);
		fixes.save(f);
		return one(org, f, p);
	}

	/* ── Managers ───────────────────────────────────────────────────── */

	@Transactional
	public FixView approve(UserPrincipal p, UUID id, FixDecision body) {
		UUID org = support.org(p);
		EntryFix f = load(org, id);
		support.requireMayDecideFor(p, f.getUserId());
		requirePending(f);
		TcSettings s = support.settings(org);
		apply(f, p, s);
		String note = body == null ? null : TcSupport.clean(body.note(), 1000);
		f.setDecisionNote(note);
		fixes.save(f);
		alerts.notify(org, f.getUserId(), new AlertService.Alert("FIX_APPROVED", "Your time fix was approved",
				support.name(p.userId()) + " approved your fix for " + TimeText.span(f.getClockIn(), f.getClockOut(), TcSupport.zone(s))
						+ (note == null ? "." : ": " + note),
				"/app/timeclock/timesheet"));
		return one(org, f, p);
	}

	@Transactional
	public FixView deny(UserPrincipal p, UUID id, FixDecision body) {
		UUID org = support.org(p);
		EntryFix f = load(org, id);
		support.requireMayDecideFor(p, f.getUserId());
		requirePending(f);
		String note = body == null ? null : TcSupport.clean(body.note(), 1000);
		if (note == null) {
			throw ApiException.badRequest("Tell them why, so they know what to do.");
		}
		f.setStatus(EntryFix.DENIED);
		decided(f, p.userId(), support.name(p.userId()));
		f.setDecisionNote(note);
		fixes.save(f);
		alerts.notify(org, f.getUserId(), new AlertService.Alert("FIX_DENIED", "Your time fix was not approved",
				support.name(p.userId()) + ": " + note, "/app/timeclock/timesheet"));
		return one(org, f, p);
	}

	/* ── Lists ──────────────────────────────────────────────────────── */

	/** Managers: every pending request. Staff: their own requests from the last 60 days. */
	@Transactional(readOnly = true)
	public List<FixView> list(UserPrincipal p) {
		support.requireUseOrAdmin(p);
		UUID org = support.org(p);
		List<EntryFix> list = support.isAdmin(p)
				? fixes.findByOrganizationIdAndStatusOrderByCreatedAtAsc(org, EntryFix.PENDING)
				: fixes.findByOrganizationIdAndUserIdAndCreatedAtGreaterThanOrderByCreatedAtDesc(org, p.userId(),
						Instant.now().minus(60, ChronoUnit.DAYS));
		return views(org, list, p);
	}

	/** Requests whose times fall in [from, to] (practice days); one person, or everyone when {@code user} is null. */
	List<FixView> inRange(UserPrincipal p, UUID org, UUID user, LocalDate from, LocalDate to, boolean pendingOnly) {
		ZoneId zone = TcSupport.zone(support.settings(org));
		Collection<String> statuses = pendingOnly ? List.of(EntryFix.PENDING)
				: List.of(EntryFix.PENDING, EntryFix.APPROVED, EntryFix.DENIED);
		List<EntryFix> list = fixes.findByOrganizationIdAndStatusInAndClockInGreaterThanEqualAndClockInLessThan(org, statuses,
				TcSupport.startOf(from, zone), TcSupport.startOf(to.plusDays(1), zone)).stream()
				.filter(f -> user == null || f.getUserId().equals(user))
				.toList();
		return views(org, list, p);
	}

	/** Pending requests per person in [from, to]. */
	Map<UUID, Long> pendingCounts(UUID org, LocalDate from, LocalDate to, ZoneId zone) {
		return fixes.findByOrganizationIdAndStatusInAndClockInGreaterThanEqualAndClockInLessThan(org, List.of(EntryFix.PENDING),
				TcSupport.startOf(from, zone), TcSupport.startOf(to.plusDays(1), zone)).stream()
				.collect(Collectors.groupingBy(EntryFix::getUserId, Collectors.counting()));
	}

	/* ── Applying ───────────────────────────────────────────────────── */

	/** Writes the requested times onto the shift (or adds it). {@code actor} null = the system did it. */
	private void apply(EntryFix f, UserPrincipal actor, TcSettings s) {
		ZoneId zone = TcSupport.zone(s);
		UUID org = f.getOrganizationId();
		support.requireEditable(org, f.getUserId(), f.getClockIn().atZone(zone).toLocalDate(), true);
		requireNoOverlap(org, f.getUserId(), f.getClockIn(), f.getClockOut(), f.getEntryId());
		TimeEntry e;
		String summary;
		if (f.getEntryId() != null) {
			e = entries.findByIdAndOrganizationId(f.getEntryId(), org)
					.orElseThrow(() -> ApiException.conflict("That shift was deleted. Ask for a missing shift instead."));
			if (e.isOpen()) {
				throw ApiException.conflict("That shift is still running.");
			}
			summary = "Fix request applied: " + TimeText.span(e.getClockIn(), e.getClockOut(), zone) + " → "
					+ TimeText.span(f.getClockIn(), f.getClockOut(), zone);
			int paid = Math.min(e.getPaidBreakMinutes(),
					(int) Math.max(0, Duration.between(f.getClockIn(), f.getClockOut()).toMinutes() - f.getBreakMinutes() - 1));
			e.setPaidBreakMinutes(paid);
			e.setAutoClosed(false);
		} else {
			e = new TimeEntry();
			e.setOrganizationId(org);
			e.setUserId(f.getUserId());
			e.setSource(TimeEntry.MANUAL);
			e.setCreatedBy(f.getUserId());
			summary = "Fix request applied: added shift " + TimeText.span(f.getClockIn(), f.getClockOut(), zone);
		}
		e.setClockIn(f.getClockIn());
		e.setClockOut(f.getClockOut());
		e.setBreakStartedAt(null);
		e.setBreakType(null);
		e.setBreakMinutes(f.getBreakMinutes());
		e.setMealTaken(f.getBreakMinutes() > 0 || e.isMealTaken());
		e.setEdited(true);
		e.setUpdatedBy(actor == null ? null : actor.userId());
		try {
			entries.saveAndFlush(e);
		} catch (DataIntegrityViolationException ex) {
			throw ApiException.conflict("Those times clash with another shift.");
		}
		if (actor == null) {
			auditor.recordSystem(e, f.getEntryId() == null ? "CREATED" : "UPDATED", summary + " (matches the schedule)", f.getReason());
		} else {
			auditor.record(actor, e, f.getEntryId() == null ? "CREATED" : "UPDATED", summary, f.getReason());
		}
		f.setEntryId(e.getId());
		f.setStatus(EntryFix.APPROVED);
		decided(f, actor == null ? null : actor.userId(), actor == null ? SYSTEM : support.name(actor.userId()));
		fixes.save(f);
	}

	/**
	 * Safe to apply without a manager: a forgotten clock-out (automatic clock-out, same clock-in) fixed to
	 * the scheduled end, or a missing shift that matches a scheduled shift at both ends.
	 */
	boolean matchesSchedule(UUID org, UUID user, TimeEntry e, Instant in, Instant out, ZoneId zone) {
		if (e != null && (!e.isAutoClosed() || Duration.between(e.getClockIn(), in).abs().compareTo(Duration.ofMinutes(5)) > 0)) {
			return false;
		}
		LocalDate day = in.atZone(zone).toLocalDate();
		for (ScheduleShift sh : schedule.between(org, user, day.minusDays(1), day.plusDays(1), zone)) {
			boolean endOk = Duration.between(sh.getEndsAt(), out).abs().compareTo(MATCH) <= 0;
			boolean startOk = Duration.between(sh.getStartsAt(), in).abs().compareTo(MATCH) <= 0;
			if (endOk && (e != null || startOk)) {
				return true;
			}
		}
		return false;
	}

	/* ── Helpers ────────────────────────────────────────────────────── */

	private void requireNoOverlap(UUID org, UUID user, Instant in, Instant out, UUID except) {
		boolean clash = entries.overlapping(org, user, in, out).stream().anyMatch(o -> !o.getId().equals(except));
		if (clash) {
			throw ApiException.conflict("Those times overlap another shift.");
		}
	}

	private static void requirePending(EntryFix f) {
		if (!EntryFix.PENDING.equals(f.getStatus())) {
			throw ApiException.conflict("This request was already answered.");
		}
	}

	private static void decided(EntryFix f, UUID by, String byName) {
		f.setDecidedBy(by);
		f.setDecidedByName(byName);
		f.setDecidedAt(Instant.now());
	}

	private EntryFix load(UUID org, UUID id) {
		return fixes.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Request not found."));
	}

	private FixView one(UUID org, EntryFix f, UserPrincipal p) {
		return views(org, List.of(f), p).get(0);
	}

	private List<FixView> views(UUID org, List<EntryFix> list, UserPrincipal p) {
		if (list.isEmpty()) {
			return List.of();
		}
		ZoneId zone = TcSupport.zone(support.settings(org));
		Map<UUID, TimeEntry> byId = entries.findAllById(list.stream().map(EntryFix::getEntryId).filter(Objects::nonNull).toList())
				.stream().collect(Collectors.toMap(TimeEntry::getId, Function.identity()));
		boolean admin = support.isAdmin(p);
		List<FixView> out = new ArrayList<>();
		for (EntryFix f : list) {
			boolean pending = EntryFix.PENDING.equals(f.getStatus());
			boolean mine = f.getUserId().equals(p.userId());
			boolean canDecide = pending && admin && (!mine || "OWNER".equalsIgnoreCase(p.role()));
			// an approved fix has already been written onto the shift: no "old" times to show
			TimeEntry e = pending ? byId.get(f.getEntryId()) : null;
			out.add(view(f, support.name(f.getUserId()), e, pending && mine, canDecide, zone));
		}
		return out;
	}

	private static FixView view(EntryFix f, String name, TimeEntry e, boolean canCancel, boolean canDecide, ZoneId zone) {
		boolean pending = EntryFix.PENDING.equals(f.getStatus());
		return new FixView(f.getId(), f.getUserId(), name, f.getEntryId(), f.getClockIn().atZone(zone).toLocalDate(),
				e == null ? null : e.getClockIn(), e == null ? null : e.getClockOut(), f.getClockIn(), f.getClockOut(),
				f.getBreakMinutes(), f.getReason(), f.getStatus(), f.getDecidedByName(), f.getDecidedAt(), f.getDecisionNote(),
				f.getCreatedAt(), canDecide, canCancel && pending);
	}
}
