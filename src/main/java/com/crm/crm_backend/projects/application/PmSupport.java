package com.crm.crm_backend.projects.application;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.billing.application.EntitlementService;
import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.organization.application.PracticeRoles;
import com.crm.crm_backend.organization.application.RolePermissions;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.organization.infrastructure.OrganizationRepository;
import com.crm.crm_backend.projects.api.PmDtos.Person;
import com.crm.crm_backend.projects.domain.PmSettings;
import com.crm.crm_backend.projects.domain.PmStatus;
import com.crm.crm_backend.projects.infrastructure.PmSettingsRepository;
import com.crm.crm_backend.projects.infrastructure.PmStatusRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** Shared Projects helpers: permissions, people, the practice's statuses and settings, linked modules. */
@Component
public class PmSupport {

	/** Every role by default: see projects, add and work on tasks. */
	public static final String USE = "projects";
	/** Owner, admin, office manager: create and delete projects, statuses, templates and settings. */
	public static final String ADMIN = "pmadmin";

	static final Set<String> PRIORITIES = Set.of("LOW", "NORMAL", "HIGH", "URGENT", "STAT");
	static final Set<String> PROJECT_PRIORITIES = Set.of("LOW", "NORMAL", "HIGH", "URGENT");
	static final Set<String> PROJECT_STATUSES = Set.of("PLANNED", "ACTIVE", "ON_HOLD", "COMPLETED", "ARCHIVED");
	static final Set<String> COLORS = Set.of("blue", "teal", "green", "amber", "red", "purple", "pink", "gray");
	static final Set<String> TONES = Set.of("gray", "blue", "amber", "green", "red", "ink", "teal");

	private final PmStatusRepository statuses;
	private final PmSettingsRepository settingsRepo;
	private final MembershipRepository memberships;
	private final UserRepository users;
	private final PracticeRoles practiceRoles;
	private final RolePermissions rolePermissions;
	private final OrganizationRepository organizations;
	private final EntitlementService entitlements;

	public PmSupport(PmStatusRepository statuses, PmSettingsRepository settingsRepo, MembershipRepository memberships,
			UserRepository users, PracticeRoles practiceRoles, RolePermissions rolePermissions, OrganizationRepository organizations,
			EntitlementService entitlements) {
		this.statuses = statuses;
		this.settingsRepo = settingsRepo;
		this.memberships = memberships;
		this.users = users;
		this.practiceRoles = practiceRoles;
		this.rolePermissions = rolePermissions;
		this.organizations = organizations;
		this.entitlements = entitlements;
	}

	/* ── Access ─────────────────────────────────────────────────────── */

	public void require(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, USE);
	}

	public void requireAdmin(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, ADMIN);
	}

	public boolean isAdmin(UserPrincipal p) {
		return RoleGuard.has(p, ADMIN);
	}

	/** Can this person use Projects at all (for alerts and assignment)? */
	public boolean canUse(UUID org, UUID userId) {
		return memberships.findByUserIdAndOrganizationId(userId, org)
				.map(m -> rolePermissions.effective(org, m.getRole().name(), m.getCustomRoleId()).contains(USE))
				.orElse(false);
	}

	/** Is another module on for this practice and allowed by its plan right now? */
	public boolean moduleOn(UUID org, BillingModule module) {
		boolean enabled = organizations.findById(org)
				.map(o -> o.getEnabledServices() != null && o.getEnabledServices().contains(module.key()))
				.orElse(false);
		return enabled && entitlements.forOrganization(org).allows(module);
	}

	/** Patient links: the CRM is on and the person may open patients. */
	public boolean canLinkPatients(UserPrincipal p) {
		return moduleOn(p.organizationId(), BillingModule.CRM) && RoleGuard.has(p, "patients");
	}

	/** Provider links: Operations is on and the person may open providers. */
	public boolean canLinkProviders(UserPrincipal p) {
		return moduleOn(p.organizationId(), BillingModule.OPERATIONS) && RoleGuard.has(p, "creds");
	}

	/** Document vault links: Operations is on and the person may open the vault. */
	public boolean canLinkVault(UserPrincipal p) {
		return moduleOn(p.organizationId(), BillingModule.OPERATIONS) && RoleGuard.has(p, "docvault");
	}

	/** The practice owner: sees every project, private ones too, and may empty the trash for good. */
	public static boolean isPracticeOwner(UserPrincipal p) {
		return "OWNER".equals(p.role());
	}

	/* ── People ─────────────────────────────────────────────────────── */

	/** Practice members who may use Projects, sorted by name. */
	public List<Person> people(UUID org) {
		List<Membership> list = memberships.findByOrganizationId(org);
		Map<String, String> names = practiceRoles.labels(org);
		Map<UUID, User> byId = users.findAllById(list.stream().map(Membership::getUserId).toList()).stream()
				.collect(Collectors.toMap(User::getId, Function.identity()));
		List<Person> out = new ArrayList<>();
		for (Membership m : list) {
			User u = byId.get(m.getUserId());
			if (u == null || !rolePermissions.effective(org, m.getRole().name(), m.getCustomRoleId()).contains(USE)) {
				continue;
			}
			String key = PracticeRoles.keyOf(m.getRole(), m.getCustomRoleId());
			out.add(new Person(u.getId(), u.getFullName(), m.getRole().name(),
					names.getOrDefault(key, PracticeRoles.defaultName(m.getRole().name()))));
		}
		out.sort(Comparator.comparing(Person::name, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
		return out;
	}

	/** Names of these users (former members too), by id. */
	public Map<UUID, String> names(java.util.Collection<UUID> ids) {
		List<UUID> wanted = ids.stream().filter(java.util.Objects::nonNull).distinct().toList();
		Map<UUID, String> out = new LinkedHashMap<>();
		users.findAllById(wanted).forEach(u -> out.put(u.getId(), u.getFullName()));
		return out;
	}

	public String name(UUID userId) {
		return userId == null ? null : users.findById(userId).map(User::getFullName).orElse("Former member");
	}

	public Optional<String> email(UUID userId) {
		return users.findById(userId).map(User::getEmail);
	}

	public Optional<String> phone(UUID userId) {
		return users.findById(userId).map(User::getPhone).filter(p -> p != null && !p.isBlank());
	}

	/** A person a task or project can be given to: a member who can use Projects. */
	public void requireAssignable(UUID org, UUID userId) {
		if (userId == null) {
			return;
		}
		if (memberships.findByUserIdAndOrganizationId(userId, org).isEmpty()) {
			throw ApiException.badRequest("That person isn't on this practice team.");
		}
		if (!canUse(org, userId)) {
			throw ApiException.badRequest(name(userId) + "'s role can't open Projects. Give the role the Projects page first.");
		}
	}

	/* ── Statuses ───────────────────────────────────────────────────── */

	/** The practice's default statuses in board order; the four defaults are created on first use. */
	@Transactional
	public List<PmStatus> statuses(UUID org) {
		List<PmStatus> list = statuses.findPracticeDefaults(org);
		if (!list.isEmpty()) {
			return list;
		}
		String[][] defaults = { { "Backlog", "gray", "false" }, { "To do", "blue", "false" },
				{ "In progress", "amber", "false" }, { "Done", "green", "true" } };
		List<PmStatus> created = new ArrayList<>();
		for (int i = 0; i < defaults.length; i++) {
			PmStatus s = new PmStatus();
			s.setOrganizationId(org);
			s.setProjectId(null);
			s.setName(defaults[i][0]);
			s.setTone(defaults[i][1]);
			s.setDone(Boolean.parseBoolean(defaults[i][2]));
			s.setPosition(i);
			created.add(statuses.save(s));
		}
		return created;
	}

	/**
	 * Board columns for a project: its own statuses when customized, otherwise the practice defaults.
	 */
	@Transactional
	public List<PmStatus> statusesForProject(UUID org, UUID projectId) {
		List<PmStatus> own = statuses.findByProject(org, projectId);
		return own.isEmpty() ? statuses(org) : own;
	}

	public boolean projectHasOwnStatuses(UUID org, UUID projectId) {
		return !statuses.findByProject(org, projectId).isEmpty();
	}

	public PmStatus status(UUID org, UUID statusId) {
		return statuses.findByIdAndOrganizationId(statusId, org)
				.orElseThrow(() -> ApiException.badRequest("That status doesn't exist any more. Reload the page."));
	}

	/** Status usable on a project board (own or practice default). */
	public PmStatus statusForProject(UUID org, UUID projectId, UUID statusId) {
		PmStatus s = status(org, statusId);
		if (s.getProjectId() == null) {
			if (projectHasOwnStatuses(org, projectId)) {
				throw ApiException.badRequest("This project has its own statuses. Pick one of those.");
			}
			return s;
		}
		if (!projectId.equals(s.getProjectId())) {
			throw ApiException.badRequest("That status belongs to another project.");
		}
		return s;
	}

	/** Where new tasks go: the first status that isn't "done". */
	public PmStatus firstOpen(UUID org) {
		List<PmStatus> list = statuses(org);
		return list.stream().filter(s -> !s.isDone()).findFirst().orElse(list.get(0));
	}

	public PmStatus firstOpen(UUID org, UUID projectId) {
		List<PmStatus> list = statusesForProject(org, projectId);
		return list.stream().filter(s -> !s.isDone()).findFirst().orElse(list.get(0));
	}

	/** Where finished tasks go when someone ticks "done": the first "done" status. */
	public PmStatus firstDone(UUID org) {
		List<PmStatus> list = statuses(org);
		return list.stream().filter(PmStatus::isDone).findFirst().orElse(list.get(list.size() - 1));
	}

	public PmStatus firstDone(UUID org, UUID projectId) {
		List<PmStatus> list = statusesForProject(org, projectId);
		return list.stream().filter(PmStatus::isDone).findFirst().orElse(list.get(list.size() - 1));
	}

	/* ── Settings ───────────────────────────────────────────────────── */

	/** The practice's settings, or the defaults (not saved) until someone changes them. */
	public PmSettings settings(UUID org) {
		return settingsRepo.findById(org).orElseGet(() -> {
			PmSettings s = new PmSettings();
			s.setOrganizationId(org);
			return s;
		});
	}

	/** Remembers that the default categories were made (saves the settings row if it didn't exist yet). */
	@Transactional
	public void markCategoriesSeeded(UUID org) {
		PmSettings s = settings(org);
		if (!s.isCategoriesSeeded()) {
			s.setCategoriesSeeded(true);
			settingsRepo.save(s);
		}
	}

	public ZoneId zone(UUID org) {
		try {
			return ZoneId.of(settings(org).getTimezone());
		} catch (Exception e) {
			return ZoneId.of("America/New_York");
		}
	}

	public LocalDate today(UUID org) {
		return LocalDate.now(zone(org));
	}

	/* ── Text ───────────────────────────────────────────────────────── */

	static String clean(String s, int max) {
		if (s == null) {
			return null;
		}
		String t = s.trim();
		if (t.isEmpty()) {
			return null;
		}
		return t.length() > max ? t.substring(0, max) : t;
	}

	static String required(String s, int max, String what) {
		String t = clean(s, max);
		if (t == null) {
			throw ApiException.badRequest(what + " is required.");
		}
		return t;
	}
}
