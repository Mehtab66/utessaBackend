package com.crm.crm_backend.timeclock.application;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.organization.application.PracticeRoles;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.AutoFillResult;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.Candidate;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.CandidatesView;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.GiveAwayRequest;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.OpenShiftRequest;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.OpenShiftView;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.TradeView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.Member;
import com.crm.crm_backend.timeclock.domain.OpenShift;
import com.crm.crm_backend.timeclock.domain.ScheduleShift;
import com.crm.crm_backend.timeclock.domain.ShiftTrade;
import com.crm.crm_backend.timeclock.infrastructure.OpenShiftRepository;
import com.crm.crm_backend.timeclock.infrastructure.ScheduleShiftRepository;
import com.crm.crm_backend.timeclock.infrastructure.ShiftTradeRepository;

/**
 * Open shifts and shift trades. Staff pick up open shifts and give their shifts to colleagues; when the person taking
 * it passes every {@link ShiftChecks check} it is approved on the spot (if the practice allows), otherwise a manager
 * decides with the reasons in front of them. Managers can also let the system fill open shifts with the best person.
 */
@Service
public class OpenShiftService {

	public static final String SYSTEM = "Automatic";
	private static final List<String> ACTIVE = List.of(ShiftTrade.OFFERED, ShiftTrade.PENDING);
	private static final String LINK = "/app/timeclock/schedule";

	private final OpenShiftRepository open;
	private final ShiftTradeRepository trades;
	private final ScheduleShiftRepository shifts;
	private final ShiftChecks checks;
	private final TcSupport support;
	private final AlertService alerts;
	private final PracticeRoles roles;

	public OpenShiftService(OpenShiftRepository open, ShiftTradeRepository trades, ScheduleShiftRepository shifts, ShiftChecks checks,
			TcSupport support, AlertService alerts, PracticeRoles roles) {
		this.open = open;
		this.trades = trades;
		this.shifts = shifts;
		this.checks = checks;
		this.support = support;
		this.alerts = alerts;
		this.roles = roles;
	}

	/* ── Open shifts (managers) ─────────────────────────────────────── */

	@Transactional
	public OpenShiftView create(UserPrincipal p, OpenShiftRequest req) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		OpenShift o = new OpenShift();
		o.setOrganizationId(org);
		o.setCreatedBy(p.userId());
		apply(org, o, req);
		open.save(o);
		notifyEligible(org, o, null);
		return view(org, o, support.allMembers(org));
	}

	@Transactional
	public OpenShiftView update(UserPrincipal p, UUID id, OpenShiftRequest req) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		OpenShift o = loadOpen(org, id);
		requireOpen(o);
		apply(org, o, req);
		open.save(o);
		return view(org, o, support.allMembers(org));
	}

	@Transactional
	public void cancel(UserPrincipal p, UUID id) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		OpenShift o = loadOpen(org, id);
		requireOpen(o);
		o.setStatus(OpenShift.CANCELLED);
		open.save(o);
		closeTrades(trades.findByOrganizationIdAndOpenShiftIdAndStatusIn(org, o.getId(), ACTIVE), ShiftTrade.CANCELLED,
				support.name(p.userId()), "The open shift was removed.");
	}

	/** People who could work it, best first: no problems, then fewest hours that week. */
	@Transactional(readOnly = true)
	public CandidatesView candidates(UserPrincipal p, UUID id) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		OpenShift o = loadOpen(org, id);
		ShiftChecks.Context c = context(org, o);
		Map<String, String> names = roles.labels(org);
		List<Candidate> list = support.members(org).values().stream()
				.map(m -> new Candidate(m.userId(), m.name(), names.getOrDefault(c.roleKey(m.userId()), m.roleName()),
						c.weekMinutes(m.userId(), day(c, o), null),
						checks.problems(c, m.userId(), o.getStartsAt(), o.getEndsAt(), null, o.getRoleKeys())))
				.sorted(Comparator.comparingInt((Candidate x) -> x.problems().size()).thenComparingLong(Candidate::weekMinutes)
						.thenComparing(Candidate::name, String.CASE_INSENSITIVE_ORDER))
				.toList();
		return new CandidatesView(o.getId(), list);
	}

	/** A manager gives the open shift to someone (their call, even if a check fails, except double-booking). */
	@Transactional
	public OpenShiftView assign(UserPrincipal p, UUID id, UUID userId) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		OpenShift o = loadOpen(org, id);
		requireOpen(o);
		if (userId == null) {
			throw ApiException.badRequest("Choose who gets the shift.");
		}
		Member m = support.member(org, userId);
		closeTrades(trades.findByOrganizationIdAndOpenShiftIdAndStatusIn(org, o.getId(), ACTIVE).stream()
				.filter(t -> m.userId().equals(t.getToUserId())).toList(), ShiftTrade.APPROVED, support.name(p.userId()), null);
		fill(o, m.userId(), p.userId(), support.name(p.userId()), true);
		return view(org, o, support.allMembers(org));
	}

	/**
	 * Fills every open shift in the range with the best person who passes every check (fewest hours that week first).
	 * Shifts nobody can work without a problem are left open for a manager.
	 */
	@Transactional
	public AutoFillResult autoFill(UserPrincipal p, LocalDate from, LocalDate to) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		ZoneId zone = TcSupport.zone(support.settings(org));
		if (from == null || to == null || to.isBefore(from) || ChronoUnit.DAYS.between(from, to) > 62) {
			throw ApiException.badRequest("Choose a range of 62 days or less.");
		}
		Instant now = Instant.now();
		List<OpenShift> list = open.findByOrganizationIdAndStartsAtGreaterThanEqualAndStartsAtLessThanOrderByStartsAtAsc(org,
				TcSupport.startOf(from, zone), TcSupport.startOf(to.plusDays(1), zone)).stream()
				.filter(o -> OpenShift.OPEN.equals(o.getStatus()) && o.getStartsAt().isAfter(now))
				.toList();
		if (list.isEmpty()) {
			return new AutoFillResult(0, 0, List.of("There are no open shifts to fill in this range."));
		}
		ShiftChecks.Context c = checks.load(org, from, to);
		Map<UUID, Member> members = support.members(org);
		int filled = 0;
		List<String> notes = new ArrayList<>();
		for (OpenShift o : list) {
			LocalDate d = day(c, o);
			Member best = members.values().stream()
					.filter(m -> !m.userId().equals(o.getReleasedBy()))
					.filter(m -> checks.problems(c, m.userId(), o.getStartsAt(), o.getEndsAt(), null, o.getRoleKeys()).isEmpty())
					.min(Comparator.comparingLong((Member m) -> c.weekMinutes(m.userId(), d, null))
							.thenComparing(Member::name, String.CASE_INSENSITIVE_ORDER))
					.orElse(null);
			String when = TimeText.span(o.getStartsAt(), o.getEndsAt(), zone);
			if (best == null) {
				notes.add(when + ": nobody can work it without a problem. It stays open.");
				continue;
			}
			c.add(fill(o, best.userId(), p.userId(), SYSTEM, true));
			notes.add(when + ": " + best.name());
			filled++;
		}
		return new AutoFillResult(filled, list.size() - filled, notes);
	}

	/**
	 * Approved time off on a scheduled day: the shift becomes an open shift and the people who can work it are asked.
	 * Returns the new open shift.
	 */
	@Transactional
	public OpenShift releaseForTimeOff(ScheduleShift sh) {
		UUID org = sh.getOrganizationId();
		closeTrades(trades.findByOrganizationIdAndShiftIdAndStatusIn(org, sh.getId(), ACTIVE), ShiftTrade.CANCELLED, SYSTEM,
				"The shift was freed up by approved time off.");
		OpenShift o = new OpenShift();
		o.setOrganizationId(org);
		o.setStartsAt(sh.getStartsAt());
		o.setEndsAt(sh.getEndsAt());
		o.setNote(TcSupport.clean("Cover for " + support.name(sh.getUserId()) + (sh.getNote() == null ? "" : " · " + sh.getNote()), 500));
		o.setSource(OpenShift.TIME_OFF);
		o.setReleasedBy(sh.getUserId());
		open.save(o);
		notifyEligible(org, o, sh.getUserId());
		return o;
	}

	/* ── Staff: pick up, give away, take ────────────────────────────── */

	@Transactional
	public TradeView pickUp(UserPrincipal p, UUID openShiftId) {
		support.requireUseOrAdmin(p);
		UUID org = support.org(p);
		OpenShift o = loadOpen(org, openShiftId);
		requireOpen(o);
		if (!canSeeOpenShift(p, o)) {
			throw ApiException.forbidden("This open shift is not available for your role.");
		}
		if (!o.getStartsAt().isAfter(Instant.now())) {
			throw ApiException.badRequest("This shift has already started.");
		}
		List<ShiftTrade> mine = trades.findByOrganizationIdAndOpenShiftIdAndStatusIn(org, o.getId(), ACTIVE).stream()
				.filter(t -> p.userId().equals(t.getToUserId())).toList();
		if (!mine.isEmpty()) {
			throw ApiException.conflict("You already asked for this shift.");
		}
		ShiftChecks.Context c = context(org, o);
		List<String> problems = checks.problems(c, p.userId(), o.getStartsAt(), o.getEndsAt(), null, o.getRoleKeys());
		if (problems.stream().anyMatch(x -> x.startsWith("Already working"))) {
			throw ApiException.conflict(problems.get(0) + ". You can't work two shifts at once.");
		}
		ShiftTrade t = new ShiftTrade();
		t.setOrganizationId(org);
		t.setKind(ShiftTrade.PICKUP);
		t.setOpenShiftId(o.getId());
		t.setToUserId(p.userId());
		t.setProblems(new ArrayList<>(problems));
		return decideOrWait(p, org, t, c.zone());
	}

	@Transactional
	public TradeView giveAway(UserPrincipal p, UUID shiftId, GiveAwayRequest req) {
		support.requireUseOrAdmin(p);
		UUID org = support.org(p);
		ScheduleShift sh = shifts.findByIdAndOrganizationId(shiftId, org).orElseThrow(() -> ApiException.notFound("Shift not found."));
		if (!sh.getUserId().equals(p.userId())) {
			throw ApiException.forbidden("You can only offer your own shifts.");
		}
		if (!sh.isPublished() || !sh.getStartsAt().isAfter(Instant.now())) {
			throw ApiException.badRequest("Only upcoming published shifts can be offered.");
		}
		if (!trades.findByOrganizationIdAndShiftIdAndStatusIn(org, sh.getId(), ACTIVE).isEmpty()) {
			throw ApiException.conflict("This shift is already being offered.");
		}
		UUID to = req == null ? null : req.toUserId();
		if (to != null) {
			if (to.equals(p.userId())) {
				throw ApiException.badRequest("Choose someone else.");
			}
			support.member(org, to);
		}
		ShiftTrade t = new ShiftTrade();
		t.setOrganizationId(org);
		t.setKind(ShiftTrade.GIVEAWAY);
		t.setShiftId(sh.getId());
		t.setFromUserId(p.userId());
		t.setToUserId(to);
		t.setStatus(ShiftTrade.OFFERED);
		t.setNote(req == null ? null : TcSupport.clean(req.note(), 500));
		trades.save(t);
		ZoneId zone = TcSupport.zone(support.settings(org));
		String when = TimeText.span(sh.getStartsAt(), sh.getEndsAt(), zone);
		String who = support.name(p.userId());
		AlertService.Alert a = new AlertService.Alert("SHIFT_OFFERED", who + " is offering a shift",
				when + (t.getNote() == null ? "" : ". “" + t.getNote() + "”") + ". Take it on the schedule if you can work it.", LINK);
		if (to != null) {
			alerts.notify(org, to, a);
		} else {
			ShiftChecks.Context c = checks.load(org, sh.getStartsAt().atZone(zone).toLocalDate(), sh.getStartsAt().atZone(zone).toLocalDate());
			Set<UUID> eligible = support.members(org).keySet().stream()
					.filter(u -> !u.equals(p.userId()))
					.filter(u -> checks.problems(c, u, sh.getStartsAt(), sh.getEndsAt(), null, List.of()).isEmpty())
					.collect(Collectors.toSet());
			alerts.notifyAll(org, eligible, a);
		}
		return tradeView(p, t, support.allMembers(org), zone, Map.of(sh.getId(), sh), Map.of());
	}

	@Transactional
	public TradeView take(UserPrincipal p, UUID tradeId) {
		support.requireUseOrAdmin(p);
		UUID org = support.org(p);
		ShiftTrade t = loadTrade(org, tradeId);
		if (!ShiftTrade.OFFERED.equals(t.getStatus())) {
			throw ApiException.conflict("This shift isn't on offer any more.");
		}
		if (p.userId().equals(t.getFromUserId())) {
			throw ApiException.badRequest("This is your own shift.");
		}
		if (t.getToUserId() != null && !t.getToUserId().equals(p.userId())) {
			throw ApiException.forbidden("This shift was offered to someone else.");
		}
		ScheduleShift sh = shifts.findByIdAndOrganizationId(t.getShiftId(), org).orElseThrow(() -> ApiException.notFound("Shift not found."));
		ZoneId zone = TcSupport.zone(support.settings(org));
		LocalDate d = sh.getStartsAt().atZone(zone).toLocalDate();
		ShiftChecks.Context c = checks.load(org, d, d);
		List<String> problems = checks.problems(c, p.userId(), sh.getStartsAt(), sh.getEndsAt(), sh.getId(), List.of());
		if (problems.stream().anyMatch(x -> x.startsWith("Already working"))) {
			throw ApiException.conflict(problems.get(0) + ". You can't work two shifts at once.");
		}
		t.setToUserId(p.userId());
		t.setProblems(new ArrayList<>(problems));
		return decideOrWait(p, org, t, zone);
	}

	/* ── Managers: approve / deny; anyone involved: cancel ──────────── */

	@Transactional
	public TradeView approve(UserPrincipal p, UUID tradeId, String note) {
		UUID org = support.org(p);
		ShiftTrade t = loadTrade(org, tradeId);
		requireCanDecide(p, t);
		t.setNote(note == null || note.isBlank() ? t.getNote() : TcSupport.clean(note, 500));
		apply(t, p.userId(), support.name(p.userId()));
		ZoneId zone = TcSupport.zone(support.settings(org));
		tell(org, t, true, support.name(p.userId()), zone);
		return tradeView(p, t, support.allMembers(org), zone, null, null);
	}

	@Transactional
	public TradeView deny(UserPrincipal p, UUID tradeId, String note) {
		UUID org = support.org(p);
		ShiftTrade t = loadTrade(org, tradeId);
		requireCanDecide(p, t);
		decided(t, ShiftTrade.DENIED, p.userId(), support.name(p.userId()));
		if (note != null && !note.isBlank()) {
			t.setNote(TcSupport.clean(note, 500));
		}
		trades.save(t);
		ZoneId zone = TcSupport.zone(support.settings(org));
		tell(org, t, false, support.name(p.userId()), zone);
		return tradeView(p, t, support.allMembers(org), zone, null, null);
	}

	@Transactional
	public void cancelTrade(UserPrincipal p, UUID tradeId) {
		support.requireUseOrAdmin(p);
		UUID org = support.org(p);
		ShiftTrade t = loadTrade(org, tradeId);
		if (!canCancel(p, t)) {
			throw ApiException.forbidden("You can't cancel this request.");
		}
		decided(t, ShiftTrade.CANCELLED, p.userId(), support.name(p.userId()));
		trades.save(t);
	}

	/* ── Views (used by the schedule) ───────────────────────────────── */

	/** Open shifts in the range. Staff get only open ones, with why they can't simply pick each up. */
	public List<OpenShiftView> openShifts(UserPrincipal p, UUID org, LocalDate from, LocalDate to, ZoneId zone, Map<UUID, Member> members,
			ShiftChecks.Context c) {
		boolean admin = support.isAdmin(p);
		List<OpenShift> list = open.findByOrganizationIdAndStartsAtGreaterThanEqualAndStartsAtLessThanOrderByStartsAtAsc(org,
				TcSupport.startOf(from, zone), TcSupport.startOf(to.plusDays(1), zone)).stream()
				.filter(o -> !OpenShift.CANCELLED.equals(o.getStatus()))
				.filter(o -> admin || OpenShift.OPEN.equals(o.getStatus()))
				.filter(o -> admin || canSeeOpenShift(p, o))
				.toList();
		if (list.isEmpty()) {
			return List.of();
		}
		Map<UUID, List<ShiftTrade>> requests = trades.findByOrganizationIdAndStatusInOrderByCreatedAtDesc(org, ACTIVE).stream()
				.filter(t -> t.getOpenShiftId() != null)
				.collect(Collectors.groupingBy(ShiftTrade::getOpenShiftId));
		Map<String, String> names = roles.labels(org);
		return list.stream().map(o -> {
			List<ShiftTrade> rs = requests.getOrDefault(o.getId(), List.of());
			boolean mine = rs.stream().anyMatch(t -> p.userId().equals(t.getToUserId()));
			List<String> myProblems = admin || !o.getStartsAt().isAfter(Instant.now()) ? List.of()
					: checks.problems(c, p.userId(), o.getStartsAt(), o.getEndsAt(), null, o.getRoleKeys());
			return view(o, zone, members, names, rs.size(), myProblems, mine);
		}).toList();
	}

	/** Active trades: all for managers; for staff, theirs and shifts offered to them or to anyone. */
	public List<TradeView> trades(UserPrincipal p, UUID org, ZoneId zone, Map<UUID, Member> members) {
		boolean admin = support.isAdmin(p);
		UUID me = p.userId();
		List<ShiftTrade> list = trades.findByOrganizationIdAndStatusInOrderByCreatedAtDesc(org, ACTIVE).stream()
				.filter(t -> admin || me.equals(t.getFromUserId()) || me.equals(t.getToUserId())
						|| (ShiftTrade.OFFERED.equals(t.getStatus()) && t.getToUserId() == null))
				.toList();
		if (list.isEmpty()) {
			return List.of();
		}
		Map<UUID, ScheduleShift> byShift = shifts.findAllById(list.stream().map(ShiftTrade::getShiftId).filter(x -> x != null).toList())
				.stream().collect(Collectors.toMap(ScheduleShift::getId, Function.identity()));
		Map<UUID, OpenShift> byOpen = open.findAllById(list.stream().map(ShiftTrade::getOpenShiftId).filter(x -> x != null).toList())
				.stream().collect(Collectors.toMap(OpenShift::getId, Function.identity()));
		return list.stream()
				.map(t -> tradeView(p, t, members, zone, byShift, byOpen))
				.filter(v -> v.startsAt() == null || v.endsAt().isAfter(Instant.now()))
				.toList();
	}

	/** Shift id → active give-away trade id, to mark offered shifts on the schedule. */
	public Map<UUID, UUID> offers(UUID org) {
		return trades.findByOrganizationIdAndStatusInOrderByCreatedAtDesc(org, ACTIVE).stream()
				.filter(t -> t.getShiftId() != null)
				.collect(Collectors.toMap(ShiftTrade::getShiftId, ShiftTrade::getId, (a, b) -> a));
	}

	/** Cancels trades on a shift that was removed or moved by a manager. */
	public void shiftGone(UUID org, UUID shiftId, String by) {
		closeTrades(trades.findByOrganizationIdAndShiftIdAndStatusIn(org, shiftId, ACTIVE), ShiftTrade.CANCELLED, by,
				"The shift was changed by a manager.");
	}

	/* ── Internals ──────────────────────────────────────────────────── */

	/** Approves on the spot when every check passes and the practice allows it; otherwise waits for a manager. */
	private TradeView decideOrWait(UserPrincipal p, UUID org, ShiftTrade t, ZoneId zone) {
		boolean auto = support.settings(org).isAutoApproveTrades() && t.getProblems().isEmpty();
		t.setStatus(ShiftTrade.PENDING);
		if (auto) {
			trades.save(t);
			apply(t, null, SYSTEM);
			tell(org, t, true, SYSTEM, zone);
		} else {
			trades.save(t);
			String who = support.name(p.userId());
			String what = ShiftTrade.PICKUP.equals(t.getKind()) ? who + " wants to pick up an open shift"
					: who + " wants to take " + support.name(t.getFromUserId()) + "'s shift";
			alerts.notifyManagers(org, p.userId(), new AlertService.Alert("SHIFT_TRADE", what,
					when(org, t, zone) + (t.getProblems().isEmpty() ? ". Needs your approval." : ". Needs your decision: "
							+ String.join("; ", t.getProblems()) + "."), LINK));
		}
		return tradeView(p, t, support.allMembers(org), zone, null, null);
	}

	/** Makes the change: fills the open shift or moves the shift to the new person. */
	private void apply(ShiftTrade t, UUID decidedBy, String decidedByName) {
		UUID org = t.getOrganizationId();
		if (ShiftTrade.PICKUP.equals(t.getKind())) {
			OpenShift o = loadOpen(org, t.getOpenShiftId());
			requireOpen(o);
			fill(o, t.getToUserId(), decidedBy, decidedByName, false);
		} else {
			ScheduleShift sh = shifts.findByIdAndOrganizationId(t.getShiftId(), org)
					.orElseThrow(() -> ApiException.notFound("That shift was removed."));
			if (t.getToUserId() == null) {
				throw ApiException.badRequest("Nobody has taken this shift yet.");
			}
			boolean clash = shifts.overlapping(org, t.getToUserId(), sh.getStartsAt(), sh.getEndsAt()).stream()
					.anyMatch(x -> !x.getId().equals(sh.getId()));
			if (clash) {
				throw ApiException.conflict(support.name(t.getToUserId()) + " already has a shift at that time.");
			}
			sh.setUserId(t.getToUserId());
			sh.setEdited(true);
			shifts.save(sh);
		}
		decided(t, ShiftTrade.APPROVED, decidedBy, decidedByName);
		trades.save(t);
	}

	/** Puts someone on an open shift: makes their (published) shift and closes other requests for it. */
	private ScheduleShift fill(OpenShift o, UUID user, UUID by, String byName, boolean tellThem) {
		UUID org = o.getOrganizationId();
		if (!shifts.overlapping(org, user, o.getStartsAt(), o.getEndsAt()).isEmpty()) {
			throw ApiException.conflict(support.name(user) + " already has a shift at that time.");
		}
		ScheduleShift sh = new ScheduleShift();
		sh.setOrganizationId(org);
		sh.setUserId(user);
		sh.setStartsAt(o.getStartsAt());
		sh.setEndsAt(o.getEndsAt());
		sh.setNote(o.getNote());
		sh.setCreatedBy(by);
		sh.setStatus(ScheduleShift.PUBLISHED);
		shifts.save(sh);
		o.setStatus(OpenShift.FILLED);
		o.setFilledBy(user);
		o.setShiftId(sh.getId());
		open.save(o);
		List<ShiftTrade> others = trades.findByOrganizationIdAndOpenShiftIdAndStatusIn(org, o.getId(), ACTIVE).stream()
				.filter(t -> !user.equals(t.getToUserId()))
				.toList();
		closeTrades(others, ShiftTrade.DENIED, byName, "Someone else got this shift.");
		if (tellThem) {
			ZoneId zone = TcSupport.zone(support.settings(org));
			alerts.notify(org, user, new AlertService.Alert("SCHEDULE", "You have a new shift",
					TimeText.span(o.getStartsAt(), o.getEndsAt(), zone) + (o.getNote() == null ? "" : ". " + o.getNote()) + ".", LINK));
		}
		return sh;
	}

	private void tell(UUID org, ShiftTrade t, boolean approved, String byName, ZoneId zone) {
		String when = when(org, t, zone);
		String by = SYSTEM.equals(byName) ? "automatically (it passed every check)" : "by " + byName;
		if (t.getToUserId() != null) {
			alerts.notify(org, t.getToUserId(), new AlertService.Alert(approved ? "SCHEDULE" : "SHIFT_TRADE",
					approved ? "The shift is yours" : "Shift request denied",
					when + ". " + (approved ? "Approved " : "Denied ") + by + "." + (t.getNote() == null || approved ? "" : " “" + t.getNote() + "”"),
					LINK));
		}
		if (t.getFromUserId() != null && approved) {
			alerts.notify(org, t.getFromUserId(), new AlertService.Alert("SCHEDULE", "Your shift was taken",
					support.name(t.getToUserId()) + " is now working " + when + ". Approved " + by + ".", LINK));
		}
		if (approved && SYSTEM.equals(byName)) {
			String what = ShiftTrade.PICKUP.equals(t.getKind()) ? support.name(t.getToUserId()) + " picked up an open shift"
					: support.name(t.getToUserId()) + " took " + support.name(t.getFromUserId()) + "'s shift";
			alerts.notifyManagers(org, t.getToUserId(), new AlertService.Alert("SHIFT_TRADE", what,
					when + ". Approved automatically: it passed every check.", LINK));
		}
	}

	private String when(UUID org, ShiftTrade t, ZoneId zone) {
		if (t.getShiftId() != null) {
			return shifts.findByIdAndOrganizationId(t.getShiftId(), org).map(s -> TimeText.span(s.getStartsAt(), s.getEndsAt(), zone))
					.orElse("A shift");
		}
		return open.findByIdAndOrganizationId(t.getOpenShiftId(), org).map(o -> TimeText.span(o.getStartsAt(), o.getEndsAt(), zone))
				.orElse("An open shift");
	}

	/** Asks the people who pass every check to pick it up. Returns how many were asked. */
	private int notifyEligible(UUID org, OpenShift o, UUID except) {
		if (!o.getStartsAt().isAfter(Instant.now())) {
			return 0;
		}
		ShiftChecks.Context c = context(org, o);
		Set<UUID> eligible = new HashSet<>();
		for (UUID u : support.members(org).keySet()) {
			if (!u.equals(except) && checks.problems(c, u, o.getStartsAt(), o.getEndsAt(), null, o.getRoleKeys()).isEmpty()) {
				eligible.add(u);
			}
		}
		alerts.notifyAll(org, eligible, new AlertService.Alert("OPEN_SHIFT", "Open shift: " + TimeText.span(o.getStartsAt(), o.getEndsAt(), c.zone()),
				(o.getNote() == null ? "" : o.getNote() + ". ") + "Pick it up on the schedule if you can work it.", LINK));
		return eligible.size();
	}

	private void closeTrades(List<ShiftTrade> list, String status, String byName, String note) {
		for (ShiftTrade t : list) {
			decided(t, status, null, byName);
			if (note != null) {
				t.setNote(note);
			}
			trades.save(t);
			if (t.getToUserId() != null && !ShiftTrade.APPROVED.equals(status)) {
				alerts.notify(t.getOrganizationId(), t.getToUserId(), new AlertService.Alert("SHIFT_TRADE", "Shift request closed", note, LINK));
			}
		}
	}

	private static void decided(ShiftTrade t, String status, UUID by, String byName) {
		t.setStatus(status);
		t.setDecidedBy(by);
		t.setDecidedByName(byName);
		t.setDecidedAt(Instant.now());
	}

	private void requireCanDecide(UserPrincipal p, ShiftTrade t) {
		support.requireAdmin(p);
		if (!ShiftTrade.PENDING.equals(t.getStatus())) {
			throw ApiException.conflict("This request was already decided.");
		}
		if (t.getToUserId() != null) {
			support.requireMayDecideFor(p, t.getToUserId());
		}
	}

	private boolean canCancel(UserPrincipal p, ShiftTrade t) {
		if (!ACTIVE.contains(t.getStatus())) {
			return false;
		}
		if (support.isAdmin(p) || p.userId().equals(t.getFromUserId())) {
			return true;
		}
		return ShiftTrade.PICKUP.equals(t.getKind()) && p.userId().equals(t.getToUserId());
	}

	private void apply(UUID org, OpenShift o, OpenShiftRequest req) {
		if (req == null || req.startsAt() == null || req.endsAt() == null) {
			throw ApiException.badRequest("Enter the start and end time.");
		}
		Instant a = req.startsAt().truncatedTo(ChronoUnit.MINUTES);
		Instant b = req.endsAt().truncatedTo(ChronoUnit.MINUTES);
		if (!b.isAfter(a)) {
			throw ApiException.badRequest("The shift must end after it starts.");
		}
		if (Duration.between(a, b).toHours() > 24) {
			throw ApiException.badRequest("A shift can't be longer than 24 hours.");
		}
		o.setStartsAt(a);
		o.setEndsAt(b);
		o.setNote(TcSupport.clean(req.note(), 500));
		Set<String> known = roles.labels(org).keySet();
		List<String> keys = req.roleKeys() == null ? List.of() : req.roleKeys().stream().filter(known::contains).distinct().toList();
		if (keys.stream().anyMatch(k -> "OWNER".equalsIgnoreCase(k)) && !support.tracksTime(org, "OWNER")) {
			throw ApiException.badRequest("Owners are not on the Time Clock schedule, so a shift cannot be limited to Owner.");
		}
		o.setRoleKeys(new ArrayList<>(keys));
	}

	private ShiftChecks.Context context(UUID org, OpenShift o) {
		ZoneId zone = TcSupport.zone(support.settings(org));
		LocalDate d = o.getStartsAt().atZone(zone).toLocalDate();
		return checks.load(org, d, d);
	}

	private static LocalDate day(ShiftChecks.Context c, OpenShift o) {
		return o.getStartsAt().atZone(c.zone()).toLocalDate();
	}

	private OpenShift loadOpen(UUID org, UUID id) {
		return open.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Open shift not found."));
	}

	private static void requireOpen(OpenShift o) {
		if (!OpenShift.OPEN.equals(o.getStatus())) {
			throw ApiException.conflict(OpenShift.FILLED.equals(o.getStatus()) ? "This shift was already filled." : "This shift was removed.");
		}
	}

	private ShiftTrade loadTrade(UUID org, UUID id) {
		return trades.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Request not found."));
	}

	private OpenShiftView view(UUID org, OpenShift o, Map<UUID, Member> members) {
		ZoneId zone = TcSupport.zone(support.settings(org));
		return view(o, zone, members, roles.labels(org), 0, List.of(), false);
	}

	private static OpenShiftView view(OpenShift o, ZoneId zone, Map<UUID, Member> members, Map<String, String> roleNames, int requests,
			List<String> myProblems, boolean mine) {
		return new OpenShiftView(o.getId(), o.getStartsAt().atZone(zone).toLocalDate(), o.getStartsAt(), o.getEndsAt(),
				Duration.between(o.getStartsAt(), o.getEndsAt()).toMinutes(), o.getNote(), o.getRoleKeys(),
				o.getRoleKeys().stream().map(k -> roleNames.getOrDefault(k, k)).toList(), o.getStatus(), o.getSource(),
				name(members, o.getReleasedBy()), name(members, o.getFilledBy()), requests, myProblems, mine);
	}

	private TradeView tradeView(UserPrincipal p, ShiftTrade t, Map<UUID, Member> members, ZoneId zone, Map<UUID, ScheduleShift> byShift,
			Map<UUID, OpenShift> byOpen) {
		Instant a = null;
		Instant b = null;
		if (t.getShiftId() != null) {
			ScheduleShift sh = byShift != null ? byShift.get(t.getShiftId())
					: shifts.findByIdAndOrganizationId(t.getShiftId(), t.getOrganizationId()).orElse(null);
			if (sh != null) {
				a = sh.getStartsAt();
				b = sh.getEndsAt();
			}
		} else if (t.getOpenShiftId() != null) {
			OpenShift o = byOpen != null ? byOpen.get(t.getOpenShiftId())
					: open.findByIdAndOrganizationId(t.getOpenShiftId(), t.getOrganizationId()).orElse(null);
			if (o != null) {
				a = o.getStartsAt();
				b = o.getEndsAt();
			}
		}
		UUID me = p.userId();
		boolean canTake = ShiftTrade.OFFERED.equals(t.getStatus()) && !me.equals(t.getFromUserId())
				&& (t.getToUserId() == null || me.equals(t.getToUserId()));
		boolean canDecide = support.isAdmin(p) && ShiftTrade.PENDING.equals(t.getStatus())
				&& (!me.equals(t.getToUserId()) || "OWNER".equalsIgnoreCase(p.role()));
		return new TradeView(t.getId(), t.getKind(), t.getStatus(), t.getShiftId(), t.getOpenShiftId(),
				a == null ? null : a.atZone(zone).toLocalDate(), a, b, t.getFromUserId(), name(members, t.getFromUserId()), t.getToUserId(),
				name(members, t.getToUserId()), t.getProblems(), t.getNote(), t.getDecidedByName(), t.getDecidedAt(), t.getCreatedAt(),
				canTake, canDecide, canCancel(p, t));
	}

	private static String name(Map<UUID, Member> members, UUID id) {
		if (id == null) {
			return null;
		}
		Member m = members.get(id);
		return m == null ? "Former member" : m.name();
	}

	private boolean canSeeOpenShift(UserPrincipal p, OpenShift o) {
		List<String> keys = o.getRoleKeys();
		if (keys == null || keys.isEmpty()) {
			return true;
		}
		String role = p.role() == null ? "" : p.role();
		return keys.stream().anyMatch(k -> k != null && k.equalsIgnoreCase(role));
	}
}
