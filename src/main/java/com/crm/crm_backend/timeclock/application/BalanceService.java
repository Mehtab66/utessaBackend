package com.crm.crm_backend.timeclock.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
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
import com.crm.crm_backend.timeclock.domain.PtoRequest;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.domain.Timesheet;
import com.crm.crm_backend.timeclock.infrastructure.BalanceEntryRepository;
import com.crm.crm_backend.timeclock.infrastructure.PtoRequestRepository;

/**
 * PTO and sick hour balances. Hours are earned from worked time when a timesheet is approved
 * (1 hour per N worked hours, up to a cap), managers can add or remove hours, and approved time off
 * is taken from the balance. Balance = earned + adjustments − approved time off.
 */
@Service
public class BalanceService {

	private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);

	private final BalanceEntryRepository ledger;
	private final PtoRequestRepository requests;
	private final TcSupport support;

	public BalanceService(BalanceEntryRepository ledger, PtoRequestRepository requests, TcSupport support) {
		this.ledger = ledger;
		this.requests = requests;
		this.support = support;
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
		List<BalanceEntry> lines = ledger.findByOrganizationIdAndUserIdOrderByCreatedAtDesc(org, subject);
		List<PtoRequest> reqs = requests.findByOrganizationIdAndUserIdOrderByStartDateDesc(org, subject);
		List<BankView> banks = List.of(bank(s, BalanceEntry.PTO, lines, reqs), bank(s, BalanceEntry.SICK, lines, reqs));
		List<LedgerView> history = lines.stream()
				.map(l -> new LedgerView(l.getId(), l.getBank(), l.getKind(), l.getHours(), l.getNote(), l.getCreatedByName(), l.getCreatedAt()))
				.toList();
		return new BalanceView(subject, name, s.isTrackBalances(), banks, history);
	}

	@Transactional(readOnly = true)
	public List<TeamBalanceRow> team(UserPrincipal p) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		TcSettings s = support.settings(org);
		Map<UUID, List<BalanceEntry>> lines = ledger.findByOrganizationId(org).stream()
				.collect(Collectors.groupingBy(BalanceEntry::getUserId));
		Map<UUID, List<PtoRequest>> reqs = requests.findByOrganizationIdOrderByStartDateDesc(org).stream()
				.collect(Collectors.groupingBy(PtoRequest::getUserId));
		List<TeamBalanceRow> rows = new ArrayList<>();
		for (Member m : support.members(org).values()) {
			List<BalanceEntry> l = lines.getOrDefault(m.userId(), List.of());
			List<PtoRequest> r = reqs.getOrDefault(m.userId(), List.of());
			rows.add(new TeamBalanceRow(m.userId(), m.name(), m.roleName(), bank(s, BalanceEntry.PTO, l, r), bank(s, BalanceEntry.SICK, l, r)));
		}
		return rows;
	}

	/** Hours left in a bank right now (approved time off already taken off). */
	public BigDecimal available(UUID org, UUID user, String bank) {
		TcSettings s = support.settings(org);
		return bank(s, bank, ledger.findByOrganizationIdAndUserIdOrderByCreatedAtDesc(org, user),
				requests.findByOrganizationIdAndUserIdOrderByStartDateDesc(org, user)).available();
	}

	private static BankView bank(TcSettings s, String bank, List<BalanceEntry> lines, List<PtoRequest> reqs) {
		BigDecimal earned = lines.stream().filter(l -> bank.equals(l.getBank())).map(BalanceEntry::getHours)
				.reduce(ZERO, BigDecimal::add);
		BigDecimal used = sum(reqs, bank, PtoRequest.APPROVED);
		BigDecimal pending = sum(reqs, bank, PtoRequest.PENDING);
		boolean sick = BalanceEntry.SICK.equals(bank);
		return new BankView(bank, label(bank), earned, used, pending, earned.subtract(used).setScale(2, RoundingMode.HALF_UP),
				sick ? s.getSickAccrualPerHours() : s.getPtoAccrualPerHours(), sick ? s.getSickCapHours() : s.getPtoCapHours());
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
		TcSettings s = support.settings(org);
		String bank = bankOf(ptoType);
		if (!s.isTrackBalances() || bank == null) {
			return;
		}
		List<PtoRequest> reqs = requests.findByOrganizationIdAndUserIdOrderByStartDateDesc(org, user).stream()
				.filter(r -> except == null || !r.getId().equals(except)).toList();
		BankView b = bank(s, bank, ledger.findByOrganizationIdAndUserIdOrderByCreatedAtDesc(org, user), reqs);
		BigDecimal left = alsoPending ? b.available().subtract(b.pending()) : b.available();
		if (hours.compareTo(left) > 0) {
			String who = self ? "You have" : support.name(user) + " has";
			throw ApiException.conflict(who + " " + fmt(left.max(BigDecimal.ZERO)) + " hours of " + label(bank).toLowerCase()
					+ " available" + (alsoPending && b.pending().signum() > 0 ? " (after pending requests)" : "")
					+ ", so " + fmt(hours) + " hours can't be " + (alsoPending ? "requested" : "approved") + ".");
		}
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
		BalanceEntry e = new BalanceEntry();
		e.setOrganizationId(org);
		e.setUserId(m.userId());
		e.setBank(bank);
		e.setKind(BalanceEntry.ADJUSTMENT);
		e.setHours(req.hours().setScale(2, RoundingMode.HALF_UP));
		e.setNote(note);
		e.setCreatedBy(p.userId());
		e.setCreatedByName(support.name(p.userId()));
		ledger.save(e);
		return mine(p, m.userId());
	}

	/**
	 * Posts the hours earned in an approved timesheet: 1 hour per N worked hours, never past the cap.
	 * Replaces anything posted for the same timesheet before (approving again is safe).
	 */
	public void accrue(UserPrincipal p, Timesheet t, long workedMinutes) {
		reverse(t);
		TcSettings s = support.settings(t.getOrganizationId());
		post(p, t, s, BalanceEntry.PTO, s.getPtoAccrualPerHours(), s.getPtoCapHours(), workedMinutes);
		post(p, t, s, BalanceEntry.SICK, s.getSickAccrualPerHours(), s.getSickCapHours(), workedMinutes);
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

	private void post(UserPrincipal p, Timesheet t, TcSettings s, String bank, BigDecimal perHours, BigDecimal cap, long workedMinutes) {
		if (perHours == null || perHours.signum() <= 0 || workedMinutes <= 0) {
			return;
		}
		BigDecimal earned = BigDecimal.valueOf(workedMinutes).divide(BigDecimal.valueOf(60), 6, RoundingMode.HALF_UP)
				.divide(perHours, 2, RoundingMode.DOWN);
		if (cap != null) {
			BigDecimal now = available(t.getOrganizationId(), t.getUserId(), bank);
			earned = earned.min(cap.subtract(now)).max(BigDecimal.ZERO);
		}
		if (earned.signum() <= 0) {
			return;
		}
		BalanceEntry e = new BalanceEntry();
		e.setOrganizationId(t.getOrganizationId());
		e.setUserId(t.getUserId());
		e.setBank(bank);
		e.setKind(BalanceEntry.ACCRUAL);
		e.setHours(earned.setScale(2, RoundingMode.HALF_UP));
		e.setTimesheetId(t.getId());
		e.setNote("Earned " + t.getPeriodStart() + " to " + t.getPeriodEnd() + " (" + PayrollService.hours(workedMinutes)
				+ " hours worked)");
		e.setCreatedBy(p.userId());
		e.setCreatedByName(support.name(p.userId()));
		ledger.save(e);
	}
}
