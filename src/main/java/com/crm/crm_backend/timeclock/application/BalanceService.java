package com.crm.crm_backend.timeclock.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.AdjustRequest;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.BalanceView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.BankView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.LedgerView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.Member;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.TeamBalanceRow;
import com.crm.crm_backend.timeclock.domain.BalanceEntry;
import com.crm.crm_backend.timeclock.domain.PtoPolicy;
import com.crm.crm_backend.timeclock.domain.PtoRequest;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.domain.Timesheet;
import com.crm.crm_backend.timeclock.infrastructure.BalanceEntryRepository;
import com.crm.crm_backend.timeclock.infrastructure.PtoRequestRepository;

/**
 * PTO and sick hour balances, run by each person's time off policy:
 * <ul>
 * <li>"per hour worked" and "per pay period" hours are earned when a timesheet is approved;</li>
 * <li>"fixed hours each year" is granted at the start of each policy year (part of a year for new hires);</li>
 * <li>at the start of a policy year, hours over the carryover limit expire;</li>
 * <li>a balance never grows past the policy's cap; managers can still add or remove hours.</li>
 * </ul>
 * Balance = ledger (earned + grants + adjustments − expired) − approved time off.
 */
@Service
public class BalanceService {

	private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);
	static final String SYSTEM = "Automatic";

	private final BalanceEntryRepository ledger;
	private final PtoRequestRepository requests;
	private final TcSupport support;
	private final PolicyResolver policies;

	public BalanceService(BalanceEntryRepository ledger, PtoRequestRepository requests, TcSupport support, PolicyResolver policies) {
		this.ledger = ledger;
		this.requests = requests;
		this.support = support;
		this.policies = policies;
	}

	/** Which balance a time off type uses, or null when it doesn't use one (holiday, bereavement, unpaid). */
	public static String bankOf(String ptoType) {
		if (ptoType == null) {
			return null;
		}
		return switch (ptoType) {
			case "VACATION", "PERSONAL" -> BalanceEntry.PTO;
			case "SICK" -> BalanceEntry.SICK;
			default -> null;
		};
	}

	static String label(String bank) {
		return BalanceEntry.SICK.equals(bank) ? "Sick time" : "Paid time off";
	}

	/* ── Reading ────────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public BalanceView mine(UserPrincipal p, UUID userId) {
		support.requireUseOrAdmin(p);
		UUID org = support.org(p);
		UUID subject = userId == null ? p.userId() : userId;
		String name;
		if (!subject.equals(p.userId())) {
			support.requireAdmin(p);
			name = support.member(org, subject).name();
		} else {
			name = support.name(subject);
		}
		TcSettings s = support.settings(org);
		LocalDate today = LocalDate.now(TcSupport.zone(s));
		PolicyResolver.Resolved r = policies.resolve(org, subject);
		List<BalanceEntry> lines = ledger.findByOrganizationIdAndUserIdOrderByCreatedAtDesc(org, subject);
		List<PtoRequest> reqs = requests.findByOrganizationIdAndUserIdOrderByStartDateDesc(org, subject);
		List<BankView> banks = List.of(bank(r, today, BalanceEntry.PTO, lines, reqs), bank(r, today, BalanceEntry.SICK, lines, reqs));
		List<LedgerView> history = lines.stream()
				.map(l -> new LedgerView(l.getId(), l.getBank(), l.getKind(), l.getHours(), l.getNote(), l.getCreatedByName(), l.getCreatedAt()))
				.toList();
		return new BalanceView(subject, name, s.isTrackBalances(), banks, history, r.has() ? r.policy().getName() : null, r.source(),
				r.hireDate());
	}

	@Transactional(readOnly = true)
	public List<TeamBalanceRow> team(UserPrincipal p) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		LocalDate today = LocalDate.now(TcSupport.zone(support.settings(org)));
		Map<UUID, PolicyResolver.Resolved> resolved = policies.resolveAll(org);
		Map<UUID, List<BalanceEntry>> lines = ledger.findByOrganizationId(org).stream()
				.collect(Collectors.groupingBy(BalanceEntry::getUserId));
		Map<UUID, List<PtoRequest>> reqs = requests.findByOrganizationIdOrderByStartDateDesc(org).stream()
				.collect(Collectors.groupingBy(PtoRequest::getUserId));
		List<TeamBalanceRow> rows = new ArrayList<>();
		for (Member m : support.members(org).values()) {
			List<BalanceEntry> l = lines.getOrDefault(m.userId(), List.of());
			List<PtoRequest> q = reqs.getOrDefault(m.userId(), List.of());
			PolicyResolver.Resolved r = resolved.get(m.userId());
			if (r == null) {
				r = new PolicyResolver.Resolved(m.userId(), null, null, null, null, null);
			}
			rows.add(new TeamBalanceRow(m.userId(), m.name(), m.roleName(), bank(r, today, BalanceEntry.PTO, l, q),
					bank(r, today, BalanceEntry.SICK, l, q), r.has() ? r.policy().getId() : null, r.has() ? r.policy().getName() : null,
					r.source(), r.hireDate(), r.employmentType()));
		}
		return rows;
	}

	/** Hours left in a bank right now (approved time off already taken off). */
	public BigDecimal available(UUID org, UUID user, String bank) {
		return total(ledger.findByOrganizationIdAndUserIdOrderByCreatedAtDesc(org, user), bank)
				.subtract(sum(requests.findByOrganizationIdAndUserIdOrderByStartDateDesc(org, user), bank, PtoRequest.APPROVED))
				.setScale(2, RoundingMode.HALF_UP);
	}

	private static BankView bank(PolicyResolver.Resolved r, LocalDate today, String bank, List<BalanceEntry> lines, List<PtoRequest> reqs) {
		BigDecimal earned = total(lines, bank);
		BigDecimal used = sum(reqs, bank, PtoRequest.APPROVED);
		BigDecimal pending = sum(reqs, bank, PtoRequest.PENDING);
		PtoPolicy p = r == null ? null : r.policy();
		String method = p == null ? PtoPolicy.NONE : p.method(bank);
		BigDecimal rate = p == null || !p.earns(bank) ? null : r.rateOn(bank, today);
		LocalDate usable = r == null ? null : r.usableFrom(bank);
		return new BankView(bank, label(bank), earned, used, pending, earned.subtract(used).setScale(2, RoundingMode.HALF_UP),
				PtoPolicy.PER_HOUR.equals(method) ? rate : null, p == null ? null : p.cap(bank), method, rate,
				p == null ? null : p.carryover(bank), usable != null && usable.isAfter(today) ? usable : null);
	}

	private static BigDecimal total(List<BalanceEntry> lines, String bank) {
		return lines.stream().filter(l -> bank.equals(l.getBank())).map(BalanceEntry::getHours).reduce(ZERO, BigDecimal::add);
	}

	private static BigDecimal sum(List<PtoRequest> reqs, String bank, String status) {
		return reqs.stream().filter(r -> status.equals(r.getStatus()) && bank.equals(bankOf(r.getPtoType())))
				.map(PtoRequest::getHours).reduce(ZERO, BigDecimal::add);
	}

	/* ── Rules used by time off ─────────────────────────────────────── */

	/**
	 * When the practice limits time off to the balance: refuses a request (or an approval) for more hours
	 * than are available. {@code alsoPending}: count other pending requests too (when asking).
	 */
	public void requireAvailable(UUID org, UUID user, String ptoType, BigDecimal hours, boolean alsoPending, UUID except, boolean self) {
		BigDecimal left = left(org, user, ptoType, alsoPending, except);
		if (left == null) {
			return;
		}
		String bank = bankOf(ptoType);
		if (hours.compareTo(left) > 0) {
			String who = self ? "You have" : support.name(user) + " has";
			throw ApiException.conflict(who + " " + fmt(left.max(BigDecimal.ZERO)) + " hours of " + label(bank).toLowerCase()
					+ " available" + (alsoPending ? " (after pending requests)" : "")
					+ ", so " + fmt(hours) + " hours can't be " + (alsoPending ? "requested" : "approved") + ".");
		}
	}

	/** Hours that can still be taken from the type's bank, or null when the balance doesn't limit it. */
	public BigDecimal left(UUID org, UUID user, String ptoType, boolean alsoPending, UUID except) {
		TcSettings s = support.settings(org);
		String bank = bankOf(ptoType);
		if (!s.isTrackBalances() || bank == null) {
			return null;
		}
		List<PtoRequest> reqs = requests.findByOrganizationIdAndUserIdOrderByStartDateDesc(org, user).stream()
				.filter(r -> except == null || !r.getId().equals(except)).toList();
		BigDecimal available = total(ledger.findByOrganizationIdAndUserIdOrderByCreatedAtDesc(org, user), bank)
				.subtract(sum(reqs, bank, PtoRequest.APPROVED));
		return alsoPending ? available.subtract(sum(reqs, bank, PtoRequest.PENDING)) : available;
	}

	private static String fmt(BigDecimal h) {
		return h.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
	}

	/* ── Changing ───────────────────────────────────────────────────── */

	/** A manager adds (positive) or removes (negative) hours, e.g. a starting balance or a correction. */
	@Transactional
	public BalanceView adjust(UserPrincipal p, AdjustRequest req) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		if (req.userId() == null) {
			throw ApiException.badRequest("Choose whose balance to change.");
		}
		Member m = support.member(org, req.userId());
		String bank = req.bank() == null ? null : req.bank().trim().toUpperCase();
		if (!BalanceEntry.PTO.equals(bank) && !BalanceEntry.SICK.equals(bank)) {
			throw ApiException.badRequest("Choose paid time off or sick time.");
		}
		if (req.hours() == null || req.hours().signum() == 0) {
			throw ApiException.badRequest("Enter the hours to add or remove.");
		}
		if (req.hours().abs().compareTo(BigDecimal.valueOf(2000)) > 0) {
			throw ApiException.badRequest("That's more hours than a year of work.");
		}
		String note = TcSupport.clean(req.note(), 500);
		if (note == null) {
			throw ApiException.badRequest("Add a short note (for example \"Starting balance\").");
		}
		BalanceEntry e = line(org, m.userId(), bank, BalanceEntry.ADJUSTMENT, req.hours(), note);
		e.setCreatedBy(p.userId());
		e.setCreatedByName(support.name(p.userId()));
		ledger.save(e);
		return mine(p, m.userId());
	}

	/**
	 * Posts the hours earned in an approved timesheet under the person's policy ("per hour worked" or
	 * "per pay period"), never past the cap. Replaces anything posted for the same timesheet before
	 * (approving again is safe). {@code p} is null when the system approved it.
	 */
	public void accrue(UserPrincipal p, Timesheet t, long workedMinutes) {
		reverse(t);
		PolicyResolver.Resolved r = policies.resolve(t.getOrganizationId(), t.getUserId());
		if (!r.has()) {
			return;
		}
		for (String bank : List.of(BalanceEntry.PTO, BalanceEntry.SICK)) {
			String method = r.policy().method(bank);
			BigDecimal rate = r.rateOn(bank, t.getPeriodEnd());
			if (!r.policy().earns(bank) || rate == null || rate.signum() <= 0) {
				continue;
			}
			BigDecimal earned;
			String why;
			if (PtoPolicy.PER_HOUR.equals(method)) {
				if (workedMinutes <= 0) {
					continue;
				}
				earned = BigDecimal.valueOf(workedMinutes).divide(BigDecimal.valueOf(60), 6, RoundingMode.HALF_UP)
						.divide(rate, 2, RoundingMode.DOWN);
				why = PayrollService.hours(workedMinutes) + " hours worked";
			} else if (PtoPolicy.PER_PERIOD.equals(method)) {
				earned = rate;
				why = "pay period";
			} else {
				continue; // yearly grants come from the yearly job
			}
			earned = capped(t.getOrganizationId(), t.getUserId(), bank, r.policy().cap(bank), earned);
			if (earned.signum() <= 0) {
				continue;
			}
			BalanceEntry e = line(t.getOrganizationId(), t.getUserId(), bank, BalanceEntry.ACCRUAL, earned,
					"Earned " + t.getPeriodStart() + " to " + t.getPeriodEnd() + " (" + why + ", " + r.policy().getName() + ")");
			e.setTimesheetId(t.getId());
			e.setCreatedBy(p == null ? null : p.userId());
			e.setCreatedByName(p == null ? SYSTEM : support.name(p.userId()));
			ledger.save(e);
		}
	}

	/** Takes back the hours earned from a timesheet that was sent back. */
	public void reverse(Timesheet t) {
		if (t.getId() == null) {
			return;
		}
		List<BalanceEntry> old = ledger.findByOrganizationIdAndTimesheetId(t.getOrganizationId(), t.getId());
		if (!old.isEmpty()) {
			ledger.deleteAll(old);
			ledger.flush();
		}
	}

	/** Never past the cap: how much of {@code hours} still fits. */
	private BigDecimal capped(UUID org, UUID user, String bank, BigDecimal cap, BigDecimal hours) {
		if (cap == null) {
			return hours;
		}
		return hours.min(cap.subtract(available(org, user, bank))).max(BigDecimal.ZERO);
	}

	/* ── The policy year (run by the yearly job) ────────────────────── */

	/** How long after a policy year starts the job still applies that year's carryover limit. */
	static final int EXPIRY_WINDOW_DAYS = 31;

	public record YearResult(int granted, int expired) {
	}

	/**
	 * For everyone in a practice, on {@code today}: grants this policy year's hours ("fixed hours each year"),
	 * and takes off hours over the carryover limit at the start of the policy year. Each is posted once
	 * (keyed by the year), so running it again changes nothing.
	 */
	@Transactional
	public YearResult runYear(UUID org, LocalDate today) {
		ZoneId zone = TcSupport.zone(support.settings(org));
		int granted = 0;
		int expired = 0;
		for (PolicyResolver.Resolved r : policies.resolveAll(org).values()) {
			if (!r.has() || r.policy().getId() == null) {
				continue;
			}
			if (r.hireDate() != null && today.isBefore(r.hireDate())) {
				continue;
			}
			LocalDate yearStart = r.yearStartOn(today);
			for (String bank : List.of(BalanceEntry.PTO, BalanceEntry.SICK)) {
				if (expire(org, r, bank, yearStart, today, zone)) {
					expired++;
				}
				if (grant(org, r, bank, yearStart, today)) {
					granted++;
				}
			}
		}
		return new YearResult(granted, expired);
	}

	private boolean expire(UUID org, PolicyResolver.Resolved r, String bank, LocalDate yearStart, LocalDate today, ZoneId zone) {
		PtoPolicy p = r.policy();
		BigDecimal keep = p.carryover(bank);
		if (keep == null || ChronoUnit.DAYS.between(yearStart, today) > EXPIRY_WINDOW_DAYS) {
			return false;
		}
		Instant cut = yearStart.atStartOfDay(zone).toInstant();
		// Only when the policy already applied before the year started (a new policy doesn't wipe old balances).
		if (p.getCreatedAt() == null || !p.getCreatedAt().isBefore(cut)) {
			return false;
		}
		String key = "expire:" + bank + ":" + yearStart;
		if (ledger.existsByOrganizationIdAndUserIdAndRefKey(org, r.userId(), key)) {
			return false;
		}
		List<BalanceEntry> before = ledger.findByOrganizationIdAndUserIdOrderByCreatedAtDesc(org, r.userId()).stream()
				.filter(l -> l.getCreatedAt() != null && l.getCreatedAt().isBefore(cut)).toList();
		BigDecimal usedBefore = requests.findByOrganizationIdAndUserIdOrderByStartDateDesc(org, r.userId()).stream()
				.filter(q -> PtoRequest.APPROVED.equals(q.getStatus()) && bank.equals(bankOf(q.getPtoType()))
						&& q.getStartDate().isBefore(yearStart))
				.map(PtoRequest::getHours).reduce(ZERO, BigDecimal::add);
		BigDecimal balance = total(before, bank).subtract(usedBefore);
		BigDecimal over = balance.subtract(keep);
		if (over.signum() <= 0) {
			return false;
		}
		BalanceEntry e = line(org, r.userId(), bank, BalanceEntry.EXPIRED, over.negate(),
				"Year starting " + yearStart + ": " + fmt(over) + " hours over the carryover limit of " + fmt(keep) + " hours ("
						+ p.getName() + ")");
		e.setRefKey(key);
		e.setCreatedByName(SYSTEM);
		ledger.save(e);
		return true;
	}

	private boolean grant(UUID org, PolicyResolver.Resolved r, String bank, LocalDate yearStart, LocalDate today) {
		PtoPolicy p = r.policy();
		if (!PtoPolicy.YEARLY.equals(p.method(bank)) || !p.earns(bank)) {
			return false;
		}
		String key = "grant:" + bank + ":" + yearStart;
		if (ledger.existsByOrganizationIdAndUserIdAndRefKey(org, r.userId(), key)) {
			return false;
		}
		BigDecimal full = r.rateOn(bank, r.hireDate() != null && r.hireDate().isAfter(yearStart) ? r.hireDate() : yearStart);
		BigDecimal amount = full;
		String note = "Yearly hours for the year starting " + yearStart + " (" + p.getName() + ")";
		LocalDate hire = r.hireDate();
		if (hire != null && hire.isAfter(yearStart) && p.isProrateFirstYear()) {
			// Joined part way through the year: their share of it
			LocalDate yearEnd = yearStart.plusYears(1);
			long all = ChronoUnit.DAYS.between(yearStart, yearEnd);
			long left = ChronoUnit.DAYS.between(hire, yearEnd);
			amount = full.multiply(BigDecimal.valueOf(left)).divide(BigDecimal.valueOf(all), 2, RoundingMode.HALF_UP);
			note = "Yearly hours from " + hire + " (joined part way through the year: " + fmt(amount) + " of " + fmt(full) + ", "
					+ p.getName() + ")";
		}
		amount = capped(org, r.userId(), bank, p.cap(bank), amount);
		if (amount.signum() <= 0) {
			return false;
		}
		BalanceEntry e = line(org, r.userId(), bank, BalanceEntry.GRANT, amount, note);
		e.setRefKey(key);
		e.setCreatedByName(SYSTEM);
		ledger.save(e);
		return true;
	}

	private static BalanceEntry line(UUID org, UUID user, String bank, String kind, BigDecimal hours, String note) {
		BalanceEntry e = new BalanceEntry();
		e.setOrganizationId(org);
		e.setUserId(user);
		e.setBank(bank);
		e.setKind(kind);
		e.setHours(hours.setScale(2, RoundingMode.HALF_UP));
		e.setNote(note);
		return e;
	}
}
