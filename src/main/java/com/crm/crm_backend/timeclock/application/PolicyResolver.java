package com.crm.crm_backend.timeclock.application;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.organization.application.PracticeRoles;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.timeclock.domain.BalanceEntry;
import com.crm.crm_backend.timeclock.domain.PolicyAssignment;
import com.crm.crm_backend.timeclock.domain.PtoPolicy;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.infrastructure.PolicyAssignmentRepository;
import com.crm.crm_backend.timeclock.infrastructure.PtoPolicyRepository;
import com.crm.crm_backend.timeclock.infrastructure.TcSettingsRepository;

/**
 * Works out which time off policy each person is on, with no setup per person:
 * a policy chosen by hand, else the first policy for their employment type (from the Staff record),
 * else the first policy for their role, else the default policy. Also gives each person's hire date
 * (Staff start date, else the day they joined the practice) for waiting periods and years of service.
 */
@Component
public class PolicyResolver {

	public static final String BY_HAND = "MANUAL";
	public static final String BY_EMPLOYMENT = "EMPLOYMENT_TYPE";
	public static final String BY_ROLE = "ROLE";
	public static final String BY_DEFAULT = "DEFAULT";

	/** A person's policy and the facts it was chosen from. {@code policy} is null when no policy applies. */
	public record Resolved(UUID userId, PtoPolicy policy, String source, LocalDate hireDate, String employmentType, String roleKey) {

		public boolean has() {
			return policy != null;
		}

		/** Whole years of service on {@code day} (0 without a hire date). */
		public int yearsOn(LocalDate day) {
			return hireDate == null || day.isBefore(hireDate) ? 0 : (int) ChronoUnit.YEARS.between(hireDate, day);
		}

		/** The earning rate for a bank on a day: the base rate, or the best tier reached by then. */
		public BigDecimal rateOn(String bank, LocalDate day) {
			if (policy == null) {
				return null;
			}
			BigDecimal rate = policy.rate(bank);
			int years = yearsOn(day);
			int best = -1;
			for (PtoPolicy.Tier t : policy.tiers(bank)) {
				if (t != null && t.rate() != null && t.afterYears() <= years && t.afterYears() > best) {
					best = t.afterYears();
					rate = t.rate();
				}
			}
			return rate;
		}

		/** First day the bank's hours may be used, or null when there is no waiting period. */
		public LocalDate usableFrom(String bank) {
			if (policy == null || hireDate == null || policy.waitingDays(bank) <= 0) {
				return null;
			}
			return hireDate.plusDays(policy.waitingDays(bank));
		}

		/** Start of the policy year that contains {@code day}. */
		public LocalDate yearStartOn(LocalDate day) {
			if (policy != null && PtoPolicy.HIRE_DATE.equals(policy.getYearStart()) && hireDate != null && !day.isBefore(hireDate)) {
				LocalDate anniversary = anniversary(hireDate, day.getYear());
				return anniversary.isAfter(day) ? anniversary(hireDate, day.getYear() - 1) : anniversary;
			}
			return LocalDate.of(day.getYear(), 1, 1);
		}

		private static LocalDate anniversary(LocalDate hire, int year) {
			// 29 Feb hires: 28 Feb in other years
			return hire.withYear(year);
		}
	}

	private final PtoPolicyRepository policies;
	private final PolicyAssignmentRepository assignments;
	private final StaffMemberRepository staff;
	private final MembershipRepository memberships;
	private final TcSettingsRepository settings;

	public PolicyResolver(PtoPolicyRepository policies, PolicyAssignmentRepository assignments, StaffMemberRepository staff,
			MembershipRepository memberships, TcSettingsRepository settings) {
		this.policies = policies;
		this.assignments = assignments;
		this.staff = staff;
		this.memberships = memberships;
		this.settings = settings;
	}

	/**
	 * The practice's policies. Before anyone has set policies up this is one unsaved "Everyone" policy
	 * built from the practice's older settings (so balances keep working the same way).
	 */
	public List<PtoPolicy> policies(UUID org) {
		List<PtoPolicy> list = policies.findByOrganizationIdOrderBySortOrderAscNameAsc(org);
		return list.isEmpty() ? List.of(starter(org)) : list;
	}

	/** Saves the starter policy the first time someone opens policies, so it can be edited. */
	public List<PtoPolicy> ensureSaved(UUID org) {
		if (!policies.existsByOrganizationId(org)) {
			policies.saveAndFlush(starter(org));
		}
		return policies.findByOrganizationIdOrderBySortOrderAscNameAsc(org);
	}

	/** The "Everyone" policy a practice starts with, from its settings (or the old defaults). */
	PtoPolicy starter(UUID org) {
		TcSettings s = settings.findById(org).orElseGet(TcSettings::new);
		PtoPolicy p = new PtoPolicy();
		p.setOrganizationId(org);
		p.setName("Everyone");
		p.setDefaultPolicy(true);
		if (s.getPtoAccrualPerHours() != null) {
			p.setPtoMethod(PtoPolicy.PER_HOUR);
			p.setPtoRate(s.getPtoAccrualPerHours());
			p.setPtoCap(s.getPtoCapHours());
		}
		if (s.getSickAccrualPerHours() != null) {
			p.setSickMethod(PtoPolicy.PER_HOUR);
			p.setSickRate(s.getSickAccrualPerHours());
			p.setSickCap(s.getSickCapHours());
		}
		return p;
	}

	public Resolved resolve(UUID org, UUID userId) {
		Membership m = memberships.findByUserIdAndOrganizationId(userId, org).orElse(null);
		StaffMember st = staff.findByOrganizationIdAndUserId(org, userId).orElse(null);
		PolicyAssignment a = assignments.findByOrganizationIdAndUserId(org, userId).orElse(null);
		return pick(userId, policies(org), a, st, m);
	}

	/** Every member's policy, loaded in one go. */
	public Map<UUID, Resolved> resolveAll(UUID org) {
		List<PtoPolicy> list = policies(org);
		Map<UUID, PolicyAssignment> byHand = assignments.findByOrganizationId(org).stream()
				.collect(Collectors.toMap(PolicyAssignment::getUserId, Function.identity(), (x, y) -> x));
		Map<UUID, StaffMember> staffByUser = staff.findByOrganizationIdAndUserIdIsNotNull(org).stream()
				.collect(Collectors.toMap(StaffMember::getUserId, Function.identity(), (x, y) -> x));
		Map<UUID, Resolved> out = new HashMap<>();
		for (Membership m : memberships.findByOrganizationId(org)) {
			out.put(m.getUserId(), pick(m.getUserId(), list, byHand.get(m.getUserId()), staffByUser.get(m.getUserId()), m));
		}
		return out;
	}

	private static Resolved pick(UUID userId, List<PtoPolicy> list, PolicyAssignment byHand, StaffMember st, Membership m) {
		String type = st == null ? null : blankToNull(st.getEmploymentType());
		String roleKey = m == null ? null : PracticeRoles.keyOf(m.getRole(), m.getCustomRoleId());
		LocalDate hire = st != null && st.getStartDate() != null ? st.getStartDate()
				: (m != null && m.getCreatedAt() != null ? m.getCreatedAt().atZone(ZoneId.of("UTC")).toLocalDate() : null);
		if (byHand != null) {
			for (PtoPolicy p : list) {
				if (byHand.getPolicyId().equals(p.getId())) {
					return new Resolved(userId, p, BY_HAND, hire, type, roleKey);
				}
			}
		}
		if (type != null) {
			String t = norm(type);
			for (PtoPolicy p : list) {
				if (p.getEmploymentTypes() != null && p.getEmploymentTypes().stream().anyMatch(x -> norm(x).equals(t))) {
					return new Resolved(userId, p, BY_EMPLOYMENT, hire, type, roleKey);
				}
			}
		}
		if (roleKey != null) {
			for (PtoPolicy p : list) {
				if (p.getRoleKeys() != null && p.getRoleKeys().contains(roleKey)) {
					return new Resolved(userId, p, BY_ROLE, hire, type, roleKey);
				}
			}
		}
		for (PtoPolicy p : list) {
			if (p.isDefaultPolicy()) {
				return new Resolved(userId, p, BY_DEFAULT, hire, type, roleKey);
			}
		}
		return new Resolved(userId, null, null, hire, type, roleKey);
	}

	static String norm(String v) {
		return v == null ? "" : v.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
	}

	private static String blankToNull(String v) {
		return v == null || v.isBlank() ? null : v.trim();
	}

	/** Paid holiday minutes for this person on a holiday, or 0. */
	public static long holidayMinutes(Resolved r, LocalDate day) {
		if (r == null || r.policy() == null || r.policy().getHolidayHours() == null || r.policy().getHolidayHours().signum() <= 0) {
			return 0;
		}
		if (r.hireDate() != null && day.isBefore(r.hireDate())) {
			return 0;
		}
		return r.policy().getHolidayHours().multiply(BigDecimal.valueOf(60)).longValue();
	}

	static boolean isBank(String bank) {
		return BalanceEntry.PTO.equals(bank) || BalanceEntry.SICK.equals(bank);
	}
}
