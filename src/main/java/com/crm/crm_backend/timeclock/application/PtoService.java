package com.crm.crm_backend.timeclock.application;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.Member;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.PtoBody;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.PtoView;
import com.crm.crm_backend.timeclock.domain.PtoRequest;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.infrastructure.PtoRequestRepository;

/** Time off requests: staff ask, managers approve or deny, approved hours flow into timesheets and payroll. */
@Service
public class PtoService {

	private static final BigDecimal MAX_HOURS_PER_DAY = BigDecimal.valueOf(24);

	private final PtoRequestRepository repo;
	private final TcSupport support;
	private final BalanceService balances;
	private final AlertService alerts;
	private final TimeOffService rules;
	private final PolicyResolver policies;
	private final ScheduleService schedule;

	public PtoService(PtoRequestRepository repo, TcSupport support, BalanceService balances, AlertService alerts, TimeOffService rules,
			PolicyResolver policies, ScheduleService schedule) {
		this.rules = rules;
		this.policies = policies;
		this.schedule = schedule;
		this.repo = repo;
		this.support = support;
		this.balances = balances;
		this.alerts = alerts;
	}

	/** scope "mine" (default) or "team" (managers). */
	@Transactional(readOnly = true)
	public List<PtoView> list(UserPrincipal p, String scope) {
		support.requireUseOrAdmin(p);
		UUID org = support.org(p);
		boolean team = "team".equalsIgnoreCase(scope);
		if (team) {
			support.requireAdmin(p);
		}
		Map<UUID, Member> members = support.allMembers(org);
		List<PtoRequest> list = team
				? repo.findByOrganizationIdOrderByStartDateDesc(org)
				: repo.findByOrganizationIdAndUserIdOrderByStartDateDesc(org, p.userId());
		return list.stream().map(r -> view(p, r, members)).toList();
	}

	@Transactional
	public PtoView create(UserPrincipal p, PtoBody body) {
		support.requireTracksTime(p);
		UUID org = support.org(p);
		String type = body.type() == null ? null : body.type().trim().toUpperCase();
		if (type == null || !TcSupport.PTO_TYPES.contains(type)) {
			throw ApiException.badRequest("Choose the type of time off.");
		}
		if (body.startDate() == null || body.endDate() == null) {
			throw ApiException.badRequest("Choose the first and last day off.");
		}
		if (body.endDate().isBefore(body.startDate())) {
			throw ApiException.badRequest("The last day can't be before the first day.");
		}
		long days = ChronoUnit.DAYS.between(body.startDate(), body.endDate()) + 1;
		if (days > 60) {
			throw ApiException.badRequest("Time off requests can cover at most 60 days. Split longer leave into parts.");
		}
		if (body.hours() == null || body.hours().signum() <= 0) {
			throw ApiException.badRequest("Enter how many hours you'll be off.");
		}
		if (body.hours().compareTo(MAX_HOURS_PER_DAY.multiply(BigDecimal.valueOf(days))) > 0) {
			throw ApiException.badRequest("That's more hours than there are in those days.");
		}
		boolean clash = repo.findByOrganizationIdAndUserIdOrderByStartDateDesc(org, p.userId()).stream()
				.filter(r -> PtoRequest.PENDING.equals(r.getStatus()) || PtoRequest.APPROVED.equals(r.getStatus()))
				.anyMatch(r -> !r.getEndDate().isBefore(body.startDate()) && !r.getStartDate().isAfter(body.endDate()));
		if (clash) {
			throw ApiException.conflict("You already have time off requested for some of those days.");
		}
		TcSettings settings = support.settings(org);
		LocalDate today = LocalDate.now(TcSupport.zone(settings));
		rules.requireAllowed(org, type, body.startDate(), body.endDate(), today);
		String bank = BalanceService.bankOf(type);
		if (bank != null) {
			PolicyResolver.Resolved pol = policies.resolve(org, p.userId());
			LocalDate usable = pol.usableFrom(bank);
			if (usable != null && body.startDate().isBefore(usable)) {
				throw ApiException.conflict("You can use " + BalanceService.label(bank).toLowerCase() + " from " + usable + " ("
						+ pol.policy().waitingDays(bank) + " days after your start date).");
			}
		}
		balances.requireAvailable(org, p.userId(), type, body.hours(), true, null, true);
		PtoRequest r = new PtoRequest();
		r.setOrganizationId(org);
		r.setUserId(p.userId());
		r.setPtoType(type);
		r.setStartDate(body.startDate());
		r.setEndDate(body.endDate());
		r.setHours(body.hours().setScale(2, java.math.RoundingMode.HALF_UP));
		r.setReason(TcSupport.clean(body.reason(), 1000));
		r.setStatus(PtoRequest.PENDING);
		repo.save(r);
		String name = support.name(p.userId());
		String what = TcSupport.label(type) + ", " + r.getStartDate() + " to " + r.getEndDate() + " ("
				+ r.getHours().stripTrailingZeros().toPlainString() + " hours)";
		if (settings.isAutoApprovePto()) {
			List<String> busy = rules.busyDays(org, p.userId(), r.getStartDate(), r.getEndDate(), r.getId());
			if (busy.isEmpty()) {
				// Passed every rule: approved with no one having to look at it
				r.setStatus(PtoRequest.APPROVED);
				r.setDecidedByName(BalanceService.SYSTEM);
				r.setDecidedAt(Instant.now());
				r.setDecisionNote("Approved automatically: it met every time off rule.");
				repo.save(r);
				int removed = clearShifts(r);
				alerts.notify(org, p.userId(), new AlertService.Alert("PTO_APPROVED", "Your time off was approved",
						what + ". It met every time off rule, so it was approved automatically." + shiftsText(removed, org),
						"/app/timeclock/time-off"));
				alerts.notifyManagers(org, p.userId(), new AlertService.Alert("PTO_AUTO_APPROVED",
						name + "'s time off was approved automatically", what + "." + shiftsText(removed, org), "/app/timeclock/time-off"));
				return view(p, r, support.allMembers(org));
			}
			alerts.notifyManagers(org, p.userId(), new AlertService.Alert("PTO_REQUESTED", name + " asked for time off",
					what + ". Needs your decision: " + String.join("; ", busy) + ".", "/app/timeclock/time-off"));
			return view(p, r, support.allMembers(org));
		}
		alerts.notifyManagers(org, p.userId(), new AlertService.Alert("PTO_REQUESTED",
				name + " asked for time off", what + ".", "/app/timeclock/time-off"));
		return view(p, r, support.allMembers(org));
	}

	@Transactional
	public PtoView decide(UserPrincipal p, UUID id, boolean approve, String note) {
		UUID org = support.org(p);
		PtoRequest r = load(org, id);
		support.requireMayDecideFor(p, r.getUserId());
		if (!PtoRequest.PENDING.equals(r.getStatus())) {
			throw ApiException.conflict("This request was already " + r.getStatus().toLowerCase() + ".");
		}
		if (approve) {
			balances.requireAvailable(org, r.getUserId(), r.getPtoType(), r.getHours(), false, r.getId(), false);
		}
		r.setStatus(approve ? PtoRequest.APPROVED : PtoRequest.DENIED);
		r.setDecidedBy(p.userId());
		r.setDecidedByName(support.name(p.userId()));
		r.setDecidedAt(Instant.now());
		r.setDecisionNote(TcSupport.clean(note, 1000));
		repo.save(r);
		int removed = approve ? clearShifts(r) : 0;
		if (!r.getUserId().equals(p.userId())) {
			alerts.notify(org, r.getUserId(), new AlertService.Alert(approve ? "PTO_APPROVED" : "PTO_DENIED",
					"Your time off was " + (approve ? "approved" : "denied"),
					TcSupport.label(r.getPtoType()) + ", " + r.getStartDate() + " to " + r.getEndDate()
							+ (r.getDecisionNote() == null ? "." : ". " + support.name(p.userId()) + ": " + r.getDecisionNote())
							+ shiftsText(removed, org),
					"/app/timeclock/time-off"));
		}
		return view(p, r, support.allMembers(org));
	}

	@Transactional
	public PtoView cancel(UserPrincipal p, UUID id) {
		support.require(p);
		UUID org = support.org(p);
		PtoRequest r = load(org, id);
		if (!canCancel(p, r)) {
			throw ApiException.conflict(r.getUserId().equals(p.userId())
					? "Approved time off that has already started can only be cancelled by a manager."
					: "You can only cancel your own requests.");
		}
		boolean wasApproved = PtoRequest.APPROVED.equals(r.getStatus());
		r.setStatus(PtoRequest.CANCELLED);
		repo.save(r);
		if (!r.getUserId().equals(p.userId())) {
			alerts.notify(org, r.getUserId(), new AlertService.Alert("PTO_CANCELLED", "Your time off was cancelled",
					support.name(p.userId()) + " cancelled your " + TcSupport.label(r.getPtoType()).toLowerCase() + ", "
							+ r.getStartDate() + " to " + r.getEndDate() + ".", "/app/timeclock/time-off"));
		} else if (wasApproved) {
			alerts.notifyManagers(org, p.userId(), new AlertService.Alert("PTO_CANCELLED",
					support.name(p.userId()) + " cancelled approved time off", TcSupport.label(r.getPtoType()) + ", "
							+ r.getStartDate() + " to " + r.getEndDate() + ".", "/app/timeclock/time-off"));
		}
		return view(p, r, support.allMembers(org));
	}

	/** Approved time off clears the person's scheduled shifts on those days (when the practice wants that). */
	private int clearShifts(PtoRequest r) {
		if (!support.settings(r.getOrganizationId()).isRemoveShiftsOnTimeOff()) {
			return 0;
		}
		long days = ChronoUnit.DAYS.between(r.getStartDate(), r.getEndDate()) + 1;
		long perDay = r.getHours().multiply(BigDecimal.valueOf(60)).divide(BigDecimal.valueOf(days), 0, java.math.RoundingMode.HALF_UP)
				.longValue();
		return schedule.removeForTimeOff(r.getOrganizationId(), r.getUserId(), r.getStartDate(), r.getEndDate(), perDay);
	}

	private String shiftsText(int removed, UUID org) {
		if (removed == 0) {
			return "";
		}
		String n = removed + (removed == 1 ? " scheduled shift was" : " scheduled shifts were");
		return support.settings(org).isOpenShiftOnTimeOff() ? " " + n + " posted as open shifts for the team to pick up."
				: " " + n + " removed.";
	}

	private boolean canCancel(UserPrincipal p, PtoRequest r) {
		if (PtoRequest.DENIED.equals(r.getStatus()) || PtoRequest.CANCELLED.equals(r.getStatus())) {
			return false;
		}
		if (support.isAdmin(p)) {
			return true;
		}
		if (!r.getUserId().equals(p.userId())) {
			return false;
		}
		return PtoRequest.PENDING.equals(r.getStatus()) || r.getStartDate().isAfter(LocalDate.now());
	}

	private PtoRequest load(UUID org, UUID id) {
		return repo.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Time off request not found."));
	}

	private PtoView view(UserPrincipal p, PtoRequest r, Map<UUID, Member> members) {
		Member m = members.get(r.getUserId());
		boolean canDecide = PtoRequest.PENDING.equals(r.getStatus()) && support.isAdmin(p)
				&& (!r.getUserId().equals(p.userId()) || "OWNER".equalsIgnoreCase(p.role()));
		String bank = BalanceService.bankOf(r.getPtoType());
		BigDecimal available = bank != null && canDecide && support.settings(r.getOrganizationId()).isTrackBalances()
				? balances.available(r.getOrganizationId(), r.getUserId(), bank) : null;
		String ruleNote = null;
		if (canDecide) {
			List<String> busy = rules.busyDays(r.getOrganizationId(), r.getUserId(), r.getStartDate(), r.getEndDate(), r.getId());
			ruleNote = busy.isEmpty() ? null : String.join("; ", busy);
		}
		return new PtoView(r.getId(), r.getUserId(), m == null ? support.name(r.getUserId()) : m.name(), r.getPtoType(),
				r.getStartDate(), r.getEndDate(), r.getHours(), r.getReason(), r.getStatus(), r.getDecidedByName(),
				r.getDecidedAt(), r.getDecisionNote(), r.getCreatedAt(), canCancel(p, r), canDecide, bank, available, ruleNote);
	}
}
