package com.crm.crm_backend.timeclock.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.organization.application.PracticeRoles;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.Member;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.AssignRequest;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.PersonPolicy;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.PoliciesView;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.PolicyRequest;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.PolicyView;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.RoleOption;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.TierView;
import com.crm.crm_backend.timeclock.domain.PolicyAssignment;
import com.crm.crm_backend.timeclock.domain.PtoPolicy;
import com.crm.crm_backend.timeclock.infrastructure.PolicyAssignmentRepository;
import com.crm.crm_backend.timeclock.infrastructure.PtoPolicyRepository;

/** Time off policies: create, change and remove them, and see (or override) who is on which. Managers of time (tcadmin). */
@Service
public class PolicyService {

	/** Employment types the Staff form offers; types already used on Staff records are added. */
	static final List<String> EMPLOYMENT_TYPES = List.of("Full-time", "Part-time", "PRN / per diem", "Contract", "Temporary", "Locum");

	private final PtoPolicyRepository repo;
	private final PolicyAssignmentRepository assignments;
	private final PolicyResolver resolver;
	private final TcSupport support;
	private final PracticeRoles roles;
	private final StaffMemberRepository staff;
	private final BalanceService balances;

	public PolicyService(PtoPolicyRepository repo, PolicyAssignmentRepository assignments, PolicyResolver resolver, TcSupport support,
			PracticeRoles roles, StaffMemberRepository staff, BalanceService balances) {
		this.repo = repo;
		this.assignments = assignments;
		this.resolver = resolver;
		this.support = support;
		this.roles = roles;
		this.staff = staff;
		this.balances = balances;
	}

	@Transactional
	public PoliciesView list(UserPrincipal p) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		List<PtoPolicy> list = resolver.ensureSaved(org);
		Map<UUID, PolicyResolver.Resolved> resolved = resolver.resolveAll(org);
		Map<UUID, Long> counts = resolved.values().stream().filter(PolicyResolver.Resolved::has)
				.collect(Collectors.groupingBy(r -> r.policy().getId(), Collectors.counting()));
		Map<String, String> roleNames = roles.labels(org);
		List<PersonPolicy> people = new ArrayList<>();
		for (Member m : support.members(org).values()) {
			PolicyResolver.Resolved r = resolved.get(m.userId());
			people.add(new PersonPolicy(m.userId(), m.name(), m.roleName(), r == null ? null : r.roleKey(), r == null ? null : r.employmentType(),
					r == null ? null : r.hireDate(), r != null && r.has() ? r.policy().getId() : null,
					r != null && r.has() ? r.policy().getName() : null, r == null ? null : r.source()));
		}
		Set<String> types = new LinkedHashSet<>(EMPLOYMENT_TYPES);
		staff.findByOrganizationIdOrderByLastNameAscFirstNameAsc(org).stream().map(StaffMember::getEmploymentType)
				.filter(t -> t != null && !t.isBlank()).map(String::trim)
				.filter(t -> types.stream().noneMatch(x -> PolicyResolver.norm(x).equals(PolicyResolver.norm(t))))
				.forEach(types::add);
		List<RoleOption> roleOptions = roles.list(org).stream().filter(r -> !r.hidden())
				.filter(r -> support.tracksTime(org, r.base()))
				.map(r -> new RoleOption(r.key(), roleNames.getOrDefault(r.key(), r.name()))).toList();
		return new PoliciesView(list.stream().map(x -> view(x, counts.getOrDefault(x.getId(), 0L).intValue())).toList(), people,
				List.copyOf(types), roleOptions, support.isAdmin(p));
	}

	@Transactional
	public PolicyView create(UserPrincipal p, PolicyRequest req) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		List<PtoPolicy> existing = resolver.ensureSaved(org);
		PtoPolicy x = new PtoPolicy();
		x.setOrganizationId(org);
		x.setSortOrder(existing.stream().mapToInt(PtoPolicy::getSortOrder).max().orElse(0) + 1);
		apply(x, req, existing);
		repo.save(x);
		afterChange(org);
		return view(x, 0);
	}

	@Transactional
	public PolicyView update(UserPrincipal p, UUID id, PolicyRequest req) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		PtoPolicy x = load(org, id);
		List<PtoPolicy> existing = repo.findByOrganizationIdOrderBySortOrderAscNameAsc(org);
		apply(x, req, existing);
		repo.save(x);
		afterChange(org);
		return view(x, 0);
	}

	@Transactional
	public void delete(UserPrincipal p, UUID id) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		PtoPolicy x = load(org, id);
		if (x.isDefaultPolicy()) {
			throw ApiException.conflict("This is the default policy. Make another policy the default first.");
		}
		assignments.deleteAll(assignments.findByOrganizationIdAndPolicyId(org, id));
		repo.delete(x);
	}

	/** Puts one person on a policy by hand, or back on the automatic match ({@code policyId} null). */
	@Transactional
	public PersonPolicy assign(UserPrincipal p, AssignRequest req) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		if (req.userId() == null) {
			throw ApiException.badRequest("Choose a person.");
		}
		Member m = support.member(org, req.userId());
		PolicyAssignment a = assignments.findByOrganizationIdAndUserId(org, m.userId()).orElse(null);
		if (req.policyId() == null) {
			if (a != null) {
				assignments.delete(a);
				assignments.flush();
			}
		} else {
			load(org, req.policyId());
			if (a == null) {
				a = new PolicyAssignment();
				a.setOrganizationId(org);
				a.setUserId(m.userId());
			}
			a.setPolicyId(req.policyId());
			a.setCreatedBy(p.userId());
			assignments.saveAndFlush(a);
		}
		afterChange(org);
		PolicyResolver.Resolved r = resolver.resolve(org, m.userId());
		return new PersonPolicy(m.userId(), m.name(), m.roleName(), r.roleKey(), r.employmentType(), r.hireDate(),
				r.has() ? r.policy().getId() : null, r.has() ? r.policy().getName() : null, r.source());
	}

	/** A new or changed "fixed hours each year" policy grants this year's hours straight away. */
	private void afterChange(UUID org) {
		repo.flush();
		balances.runYear(org, java.time.LocalDate.now(TcSupport.zone(support.settings(org))));
	}

	/* ── Rules for a valid policy ───────────────────────────────────── */

	private void apply(PtoPolicy x, PolicyRequest req, List<PtoPolicy> existing) {
		String name = TcSupport.clean(req.name(), 120);
		if (name == null) {
			throw ApiException.badRequest("Give the policy a name, for example \"Full-time staff\".");
		}
		for (PtoPolicy o : existing) {
			if (!o.getId().equals(x.getId()) && o.getName().equalsIgnoreCase(name)) {
				throw ApiException.conflict("There is already a policy called \"" + o.getName() + "\".");
			}
		}
		x.setName(name);
		if (req.sortOrder() != null) {
			x.setSortOrder(req.sortOrder());
		}

		// Who it applies to: one policy per employment type and per role
		List<String> types = cleanList(req.employmentTypes(), 60);
		List<String> roleKeys = cleanList(req.roleKeys(), 80);
		for (PtoPolicy o : existing) {
			if (o.getId().equals(x.getId())) {
				continue;
			}
			for (String t : types) {
				if (o.getEmploymentTypes().stream().anyMatch(v -> PolicyResolver.norm(v).equals(PolicyResolver.norm(t)))) {
					throw ApiException.conflict("\"" + t + "\" staff are already on the \"" + o.getName() + "\" policy.");
				}
			}
			for (String k : roleKeys) {
				if (o.getRoleKeys().contains(k)) {
					throw ApiException.conflict("That role is already on the \"" + o.getName() + "\" policy.");
				}
			}
		}
		x.setEmploymentTypes(new ArrayList<>(types));
		x.setRoleKeys(new ArrayList<>(roleKeys));

		String yearStart = req.yearStart() == null ? PtoPolicy.JAN1 : req.yearStart().trim().toUpperCase();
		if (!PtoPolicy.JAN1.equals(yearStart) && !PtoPolicy.HIRE_DATE.equals(yearStart)) {
			throw ApiException.badRequest("The policy year starts on January 1 or on each person's hire date.");
		}
		x.setYearStart(yearStart);

		x.setPtoMethod(method(req.ptoMethod()));
		x.setPtoRate(rate(x.getPtoMethod(), req.ptoRate(), "paid time off"));
		x.setPtoTiers(tiers(req.ptoTiers(), x.getPtoMethod()));
		x.setPtoCap(hours(req.ptoCap(), "The paid time off cap"));
		x.setPtoCarryover(hours(req.ptoCarryover(), "Paid time off carryover"));
		x.setPtoWaitingDays(days(req.ptoWaitingDays()));

		x.setSickMethod(method(req.sickMethod()));
		x.setSickRate(rate(x.getSickMethod(), req.sickRate(), "sick time"));
		x.setSickCap(hours(req.sickCap(), "The sick time cap"));
		x.setSickCarryover(hours(req.sickCarryover(), "Sick time carryover"));
		x.setSickWaitingDays(days(req.sickWaitingDays()));

		x.setProrateFirstYear(req.prorateFirstYear() == null || req.prorateFirstYear());
		BigDecimal hol = req.holidayHours() == null ? BigDecimal.ZERO : req.holidayHours();
		if (hol.signum() < 0 || hol.compareTo(BigDecimal.valueOf(24)) > 0) {
			throw ApiException.badRequest("Holiday pay must be 0 to 24 hours a holiday.");
		}
		x.setHolidayHours(hol.setScale(2, RoundingMode.HALF_UP));
		BigDecimal mult = req.holidayWorkMultiplier();
		if (mult != null && mult.signum() > 0) {
			if (mult.compareTo(BigDecimal.ONE) < 0 || mult.compareTo(BigDecimal.valueOf(3)) > 0) {
				throw ApiException.badRequest("Pay for working on a holiday must be between 1x and 3x.");
			}
			x.setHolidayWorkMultiplier(mult.compareTo(BigDecimal.ONE) == 0 ? null : mult.setScale(2, RoundingMode.HALF_UP));
		} else {
			x.setHolidayWorkMultiplier(null);
		}

		boolean makeDefault = Boolean.TRUE.equals(req.isDefault());
		if (!makeDefault && x.isDefaultPolicy()) {
			throw ApiException.conflict("This is the default policy. Make another policy the default instead.");
		}
		if (makeDefault && !x.isDefaultPolicy()) {
			for (PtoPolicy o : existing) {
				if (o.isDefaultPolicy() && !o.getId().equals(x.getId())) {
					o.setDefaultPolicy(false);
					repo.saveAndFlush(o);
				}
			}
			x.setDefaultPolicy(true);
		}
		if (existing.stream().noneMatch(PtoPolicy::isDefaultPolicy) && !x.isDefaultPolicy()) {
			x.setDefaultPolicy(true); // there must always be one
		}
	}

	private static String method(String v) {
		String m = v == null || v.isBlank() ? PtoPolicy.NONE : v.trim().toUpperCase();
		if (!PtoPolicy.METHODS.contains(m)) {
			throw ApiException.badRequest("Choose how time is earned.");
		}
		return m;
	}

	private static BigDecimal rate(String method, BigDecimal v, String what) {
		if (PtoPolicy.NONE.equals(method)) {
			return null;
		}
		if (v == null || v.signum() <= 0) {
			throw ApiException.badRequest(switch (method) {
				case PtoPolicy.PER_HOUR -> "Enter how many worked hours earn 1 hour of " + what + ".";
				case PtoPolicy.PER_PERIOD -> "Enter the hours of " + what + " earned each pay period.";
				default -> "Enter the hours of " + what + " given each year.";
			});
		}
		int max = PtoPolicy.PER_PERIOD.equals(method) ? 200 : 2000;
		if (v.compareTo(BigDecimal.valueOf(max)) > 0 || (PtoPolicy.PER_HOUR.equals(method) && v.compareTo(BigDecimal.ONE) < 0)) {
			throw ApiException.badRequest("That " + what + " rate isn't in a sensible range.");
		}
		return v.setScale(2, RoundingMode.HALF_UP);
	}

	private static List<PtoPolicy.Tier> tiers(List<TierView> in, String method) {
		if (in == null || in.isEmpty() || PtoPolicy.NONE.equals(method)) {
			return new ArrayList<>();
		}
		Set<Integer> seen = new HashSet<>();
		List<PtoPolicy.Tier> out = new ArrayList<>();
		for (TierView t : in) {
			if (t == null) {
				continue;
			}
			if (t.afterYears() < 1 || t.afterYears() > 50) {
				throw ApiException.badRequest("Years of service steps must be 1 to 50 years.");
			}
			if (!seen.add(t.afterYears())) {
				throw ApiException.badRequest("Each years of service step can be used once.");
			}
			out.add(new PtoPolicy.Tier(t.afterYears(), rate(method, t.rate(), "paid time off")));
		}
		out.sort(Comparator.comparingInt(PtoPolicy.Tier::afterYears));
		return out;
	}

	/** Blank = no limit; otherwise 0 … 2000 hours. */
	private static BigDecimal hours(BigDecimal v, String label) {
		if (v == null) {
			return null;
		}
		if (v.signum() < 0 || v.compareTo(BigDecimal.valueOf(2000)) > 0) {
			throw ApiException.badRequest(label + " must be 0 to 2000 hours (or blank for no limit).");
		}
		return v.setScale(2, RoundingMode.HALF_UP);
	}

	private static int days(Integer v) {
		if (v == null) {
			return 0;
		}
		if (v < 0 || v > 730) {
			throw ApiException.badRequest("The waiting period must be 0 to 730 days.");
		}
		return v;
	}

	private static List<String> cleanList(List<String> in, int max) {
		if (in == null) {
			return List.of();
		}
		LinkedHashSet<String> out = new LinkedHashSet<>();
		for (String v : in) {
			String c = TcSupport.clean(v, max);
			if (c != null) {
				out.add(c);
			}
		}
		return List.copyOf(out);
	}

	private PtoPolicy load(UUID org, UUID id) {
		return repo.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Policy not found."));
	}

	static PolicyView view(PtoPolicy x, int people) {
		return new PolicyView(x.getId(), x.getName(), x.isDefaultPolicy(), x.getEmploymentTypes(), x.getRoleKeys(), x.getSortOrder(),
				x.getYearStart(), x.getPtoMethod(), x.getPtoRate(),
				x.getPtoTiers() == null ? List.of() : x.getPtoTiers().stream().map(t -> new TierView(t.afterYears(), t.rate())).toList(),
				x.getPtoCap(), x.getPtoCarryover(), x.getPtoWaitingDays(), x.getSickMethod(), x.getSickRate(), x.getSickCap(),
				x.getSickCarryover(), x.getSickWaitingDays(), x.isProrateFirstYear(), x.getHolidayHours(), x.getHolidayWorkMultiplier(),
				people);
	}
}
