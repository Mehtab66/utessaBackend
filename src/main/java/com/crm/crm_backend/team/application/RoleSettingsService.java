package com.crm.crm_backend.team.application;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.organization.application.MembershipAccess;
import com.crm.crm_backend.organization.application.PracticeRoles;
import com.crm.crm_backend.organization.application.PracticeRoles.RoleInfo;
import com.crm.crm_backend.organization.application.RolePermissions;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.domain.OrgRole;
import com.crm.crm_backend.organization.domain.PracticeRole;
import com.crm.crm_backend.organization.domain.RolePermissionSetting;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.organization.infrastructure.PracticeRoleRepository;
import com.crm.crm_backend.organization.infrastructure.RolePermissionSettingRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.PermissionCatalog;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.team.domain.AccessAuditEntry;
import com.crm.crm_backend.team.domain.Invitation;
import com.crm.crm_backend.team.infrastructure.AccessAuditRepository;
import com.crm.crm_backend.team.infrastructure.InvitationRepository;

/**
 * Roles and permissions settings: the practice's role list (built-in roles and roles it added) and
 * which pages each role may use. Strict role-based access — settings are per role, never per person.
 * The owner role is locked to full access, and the owner/admin-only rights (team, billing, settings)
 * can't be given or taken here, so an added role never gets them.
 */
@Service
public class RoleSettingsService {

	/** One role on the settings screen. role is its key: a built-in role name, or an added role's id. */
	public record RoleRow(String role, String label, String description, String icon, boolean builtIn, boolean hidden,
			int people, int invites, boolean locked, boolean customized, List<String> permissions) {
	}

	public record RoleSettings(List<PermissionCatalog.Group> groups, List<RoleRow> roles, List<String> alwaysOn,
			List<String> ownerAdminOnly, List<String> icons) {
	}

	/** One row of the Customize roles panel, in its new order. key is null for a role being added. */
	public record LayoutRole(String key, String name, String description, String icon, boolean hidden, String copyFrom) {
	}

	/** An added role to delete; people and open invites on it move to moveTo. */
	public record LayoutDelete(String key, String moveTo) {
	}

	public record LayoutRequest(List<LayoutRole> roles, List<LayoutDelete> deleted) {
	}

	private static final int MAX_ROLES = 40;

	private final RolePermissionSettingRepository settings;
	private final PracticeRoleRepository practiceRoleRows;
	private final PracticeRoles practiceRoles;
	private final RolePermissions rolePermissions;
	private final MembershipRepository memberships;
	private final MembershipAccess membershipAccess;
	private final InvitationRepository invitations;
	private final UserRepository users;
	private final AccessAuditRepository audit;

	public RoleSettingsService(RolePermissionSettingRepository settings, PracticeRoleRepository practiceRoleRows,
			PracticeRoles practiceRoles, RolePermissions rolePermissions, MembershipRepository memberships,
			MembershipAccess membershipAccess, InvitationRepository invitations, UserRepository users,
			AccessAuditRepository audit) {
		this.settings = settings;
		this.practiceRoleRows = practiceRoleRows;
		this.practiceRoles = practiceRoles;
		this.rolePermissions = rolePermissions;
		this.memberships = memberships;
		this.membershipAccess = membershipAccess;
		this.invitations = invitations;
		this.users = users;
		this.audit = audit;
	}

	@Transactional(readOnly = true)
	public RoleSettings get(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, TeamService.PERM);
		UUID org = p.organizationId();
		Map<String, Set<String>> editable = rolePermissions.editable(org);
		Map<UUID, Set<String>> custom = rolePermissions.custom(org);
		Set<String> customized = rolePermissions.customized(org);
		Map<String, Integer> people = new HashMap<>();
		for (Membership m : memberships.findByOrganizationId(org)) {
			people.merge(PracticeRoles.keyOf(m.getRole(), m.getCustomRoleId()), 1, Integer::sum);
		}
		Map<String, Integer> invites = new HashMap<>();
		Instant now = Instant.now();
		for (Invitation i : openInvites(org)) {
			if (i.isOpen(now)) {
				invites.merge(PracticeRoles.keyOf(i.getRole(), i.getCustomRoleId()), 1, Integer::sum);
			}
		}
		List<RoleRow> rows = new ArrayList<>();
		for (RoleInfo r : practiceRoles.list(org)) {
			Set<String> keys = r.builtIn() ? editable.get(r.key()) : custom.getOrDefault(r.customId(), Set.of());
			rows.add(new RoleRow(r.key(), r.name(), r.description(), r.icon(), r.builtIn(), r.hidden(),
					people.getOrDefault(r.key(), 0), invites.getOrDefault(r.key(), 0), r.locked(),
					r.builtIn() && customized.contains(r.key()),
					PermissionCatalog.EDITABLE.stream().filter(keys::contains).sorted().toList()));
		}
		return new RoleSettings(PermissionCatalog.GROUPS, rows, List.copyOf(PermissionCatalog.ALWAYS),
				PermissionCatalog.OWNER_ADMIN_ONLY.stream().sorted().toList(), PracticeRoles.ICONS.stream().sorted().toList());
	}

	/* ══ Pages a role may use ══════════════════════════════════════════ */

	@Transactional
	public RoleSettings update(UserPrincipal p, String key, List<String> permissions) {
		RoleGuard.requireOrgAccess(p, TeamService.PERM);
		UUID org = p.organizationId();
		RoleInfo role = editableRole(org, key);
		Set<String> wanted = new LinkedHashSet<>();
		for (String k : permissions == null ? List.<String>of() : permissions) {
			if (!PermissionCatalog.EDITABLE.contains(k)) {
				throw ApiException.badRequest("Unknown permission: " + k);
			}
			wanted.add(k);
		}
		Set<String> before;
		if (role.builtIn()) {
			before = rolePermissions.editable(org).get(role.key());
			RolePermissionSetting s = settings.findByOrganizationIdAndRole(org, role.key()).orElseGet(() -> {
				RolePermissionSetting n = new RolePermissionSetting();
				n.setOrganizationId(org);
				n.setRole(role.key());
				return n;
			});
			s.setPermissions(new ArrayList<>(wanted));
			s.setUpdatedBy(p.userId());
			settings.saveAndFlush(s);
		} else {
			PracticeRole r = practiceRoleRows.findByIdAndOrganizationId(role.customId(), org)
					.orElseThrow(() -> ApiException.notFound("Unknown role."));
			before = new HashSet<>(r.getPermissions());
			r.setPermissions(new ArrayList<>(wanted));
			r.setUpdatedBy(p.userId());
			practiceRoleRows.saveAndFlush(r);
		}
		rolePermissions.evict(org);
		record(p, role.name() + " role", "ROLE_PERMISSIONS_CHANGED", describe(before, wanted));
		return get(p);
	}

	/** A built-in role's pages back to the default. */
	@Transactional
	public RoleSettings reset(UserPrincipal p, String key) {
		RoleGuard.requireOrgAccess(p, TeamService.PERM);
		UUID org = p.organizationId();
		RoleInfo role = editableRole(org, key);
		if (!role.builtIn()) {
			throw ApiException.badRequest("Only built-in roles have a default to go back to.");
		}
		settings.findByOrganizationIdAndRole(org, role.key()).ifPresent(s -> {
			settings.delete(s);
			settings.flush();
		});
		rolePermissions.evict(org);
		record(p, role.name() + " role", "ROLE_PERMISSIONS_CHANGED", "Reset to default");
		return get(p);
	}

	/* ══ Customize roles: add, rename, reorder, hide, delete ═══════════ */

	@Transactional
	public RoleSettings saveLayout(UserPrincipal p, LayoutRequest req) {
		RoleGuard.requireOrgAccess(p, TeamService.PERM);
		UUID org = p.organizationId();
		List<LayoutRole> wanted = req == null || req.roles() == null ? List.of() : req.roles();
		List<LayoutDelete> deleted = req == null || req.deleted() == null ? List.of() : req.deleted();
		List<RoleInfo> current = practiceRoles.list(org);
		Map<String, RoleInfo> byKey = new HashMap<>();
		current.forEach(r -> byKey.put(r.key(), r));

		// Which roles go away, and where their people move
		Set<String> deleting = new HashSet<>();
		for (LayoutDelete d : deleted) {
			RoleInfo r = byKey.get(d.key());
			if (r == null) {
				continue; // already gone
			}
			if (r.builtIn()) {
				throw ApiException.badRequest(r.name() + " is a built-in role. You can hide it, but not delete it.");
			}
			deleting.add(r.key());
		}

		// Validate the new list
		if (wanted.size() > MAX_ROLES) {
			throw ApiException.badRequest("A practice can have up to " + MAX_ROLES + " roles.");
		}
		Set<String> names = new HashSet<>();
		Set<String> seen = new HashSet<>();
		for (LayoutRole w : wanted) {
			RoleInfo r = w.key() == null ? null : byKey.get(w.key());
			if (w.key() != null && (r == null || deleting.contains(r.key()))) {
				throw ApiException.badRequest("That role no longer exists. Reload the page and try again.");
			}
			if (r != null && !seen.add(r.key())) {
				throw ApiException.badRequest("A role is listed twice.");
			}
			String name = r != null && r.locked() ? r.name() : clean(w.name());
			if (name == null) {
				throw ApiException.badRequest("Every role needs a name.");
			}
			if (name.length() > 80) {
				throw ApiException.badRequest("Role names can be up to 80 characters.");
			}
			if (!names.add(name.toLowerCase(Locale.ROOT))) {
				throw ApiException.badRequest("Two roles are called “" + name + "”. Give each role its own name.");
			}
			if (clean(w.description()) != null && clean(w.description()).length() > 300) {
				throw ApiException.badRequest("Descriptions can be up to 300 characters.");
			}
			if (w.icon() != null && !PracticeRoles.ICONS.contains(w.icon())) {
				throw ApiException.badRequest("Choose an icon from the list.");
			}
		}

		Map<String, Integer> people = peopleByKey(org, true);
		// Hidden roles can't be given to anyone, so they must be empty
		for (LayoutRole w : wanted) {
			RoleInfo r = w.key() == null ? null : byKey.get(w.key());
			if (w.hidden() && r != null && !r.hidden()) {
				if (r.locked()) {
					throw ApiException.badRequest("The owner role can't be hidden.");
				}
				if (people.getOrDefault(r.key(), 0) > 0) {
					throw ApiException.badRequest(r.name() + " still has people or open invites. Move them to another role before hiding it.");
				}
			}
		}

		// Delete roles the practice added, moving their people and open invites first
		Map<String, RoleInfo> keep = new HashMap<>(byKey);
		deleting.forEach(keep::remove);
		for (LayoutDelete d : deleted) {
			RoleInfo r = byKey.get(d.key());
			if (r == null || !deleting.contains(r.key())) {
				continue;
			}
			if (people.getOrDefault(r.key(), 0) > 0) {
				RoleInfo to = d.moveTo() == null ? null : keep.get(d.moveTo());
				if (to == null || to.locked()) {
					throw ApiException.badRequest("Choose a role to move the people on " + r.name() + " to.");
				}
				boolean toHidden = wanted.stream().anyMatch(w -> to.key().equals(w.key()) && w.hidden());
				if (toHidden) {
					throw ApiException.badRequest("Move the people on " + r.name() + " to a role that isn't hidden.");
				}
				moveEveryone(p, org, r, to);
			}
			practiceRoleRows.findByIdAndOrganizationId(r.customId(), org).ifPresent(practiceRoleRows::delete);
			record(p, r.name() + " role", "ROLE_DELETED", null);
		}
		practiceRoleRows.flush();

		// Save names, order, icons and hidden; add the new roles
		Map<String, PracticeRole> builtInRows = new HashMap<>();
		Map<UUID, PracticeRole> customRows = new HashMap<>();
		for (PracticeRole row : practiceRoleRows.findByOrganizationId(org)) {
			if (row.isBuiltIn()) {
				builtInRows.put(row.getBuiltinRole(), row);
			} else {
				customRows.put(row.getId(), row);
			}
		}
		int order = 0;
		Set<String> placed = new HashSet<>();
		List<String> added = new ArrayList<>();
		for (LayoutRole w : wanted) {
			order += 10;
			RoleInfo r = w.key() == null ? null : byKey.get(w.key());
			String name = r != null && r.locked() ? null : clean(w.name());
			String icon = w.icon() == null ? (r == null ? "user" : r.icon()) : w.icon();
			if (r == null) {
				PracticeRole n = new PracticeRole();
				n.setOrganizationId(org);
				n.setName(name);
				n.setDescription(clean(w.description()));
				n.setIcon(icon);
				n.setSortOrder(order);
				n.setHidden(w.hidden());
				n.setPermissions(new ArrayList<>(copyPages(org, keep, w.copyFrom())));
				n.setUpdatedBy(p.userId());
				practiceRoleRows.save(n);
				added.add(name);
			} else if (r.builtIn()) {
				PracticeRole row = builtInRows.computeIfAbsent(r.key(), k -> {
					PracticeRole n = new PracticeRole();
					n.setOrganizationId(org);
					n.setBuiltinRole(k);
					return n;
				});
				row.setName(name == null || name.equals(PracticeRoles.defaultName(r.key())) ? null : name);
				String desc = clean(w.description());
				row.setDescription(desc == null || desc.equals(PracticeRoles.defaultDescription(r.key())) ? null : desc);
				row.setIcon(icon.equals(PracticeRoles.defaultIcon(r.key())) ? null : icon);
				row.setSortOrder(order);
				row.setHidden(!r.locked() && w.hidden());
				row.setUpdatedBy(p.userId());
				practiceRoleRows.save(row);
				placed.add(r.key());
			} else {
				PracticeRole row = customRows.get(r.customId());
				row.setName(name);
				row.setDescription(clean(w.description()));
				row.setIcon(icon);
				row.setSortOrder(order);
				row.setHidden(w.hidden());
				row.setUpdatedBy(p.userId());
				practiceRoleRows.save(row);
				placed.add(r.key());
			}
		}
		// Roles the request left out (for example added in another tab) keep their place after the rest
		for (RoleInfo r : keep.values()) {
			if (placed.contains(r.key())) {
				continue;
			}
			order += 10;
			if (r.builtIn()) {
				PracticeRole row = builtInRows.get(r.key());
				if (row == null) {
					row = new PracticeRole();
					row.setOrganizationId(org);
					row.setBuiltinRole(r.key());
				}
				row.setSortOrder(order);
				practiceRoleRows.save(row);
			} else if (customRows.containsKey(r.customId())) {
				customRows.get(r.customId()).setSortOrder(order);
				practiceRoleRows.save(customRows.get(r.customId()));
			}
		}
		practiceRoleRows.flush();
		rolePermissions.evict(org);
		record(p, "Role list", "ROLES_CUSTOMIZED", added.isEmpty() ? "Names, order or icons changed" : "Added: " + String.join(", ", added));
		return get(p);
	}

	/** Built-in roles get their standard names, descriptions, icons and order back and show again. Added roles stay. */
	@Transactional
	public RoleSettings resetLayout(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, TeamService.PERM);
		UUID org = p.organizationId();
		int order = PracticeRoles.defaultOrder(PermissionCatalog.ROLES.get(PermissionCatalog.ROLES.size() - 1));
		for (PracticeRole row : practiceRoleRows.findByOrganizationId(org).stream()
				.sorted((a, b) -> Integer.compare(a.getSortOrder(), b.getSortOrder())).toList()) {
			if (row.isBuiltIn()) {
				practiceRoleRows.delete(row);
			} else {
				order += 10;
				row.setSortOrder(order);
				practiceRoleRows.save(row);
			}
		}
		practiceRoleRows.flush();
		rolePermissions.evict(org);
		record(p, "Role list", "ROLES_CUSTOMIZED", "Built-in roles reset to their standard names and order");
		return get(p);
	}

	/* ══ helpers ═══════════════════════════════════════════════════════ */

	private RoleInfo editableRole(UUID org, String key) {
		RoleInfo r = practiceRoles.find(org, key).orElseThrow(() -> ApiException.notFound("Unknown role."));
		if (r.locked()) {
			throw ApiException.forbidden("The owner always has full access.");
		}
		return r;
	}

	/** The pages a new role starts with: a copy of another role's, or none. */
	private Set<String> copyPages(UUID org, Map<String, RoleInfo> keep, String fromKey) {
		if (fromKey == null || fromKey.isBlank()) {
			return Set.of();
		}
		RoleInfo from = keep.get(fromKey);
		if (from == null) {
			return Set.of();
		}
		if (from.builtIn()) {
			return rolePermissions.editable(org).getOrDefault(from.key(), Set.of());
		}
		return rolePermissions.custom(org).getOrDefault(from.customId(), Set.of());
	}

	/** People plus (optionally) open invites on each role key. */
	private Map<String, Integer> peopleByKey(UUID org, boolean withInvites) {
		Map<String, Integer> out = new HashMap<>();
		for (Membership m : memberships.findByOrganizationId(org)) {
			out.merge(PracticeRoles.keyOf(m.getRole(), m.getCustomRoleId()), 1, Integer::sum);
		}
		if (withInvites) {
			Instant now = Instant.now();
			for (Invitation i : openInvites(org)) {
				if (i.isOpen(now)) {
					out.merge(PracticeRoles.keyOf(i.getRole(), i.getCustomRoleId()), 1, Integer::sum);
				}
			}
		}
		return out;
	}

	private void moveEveryone(UserPrincipal p, UUID org, RoleInfo from, RoleInfo to) {
		OrgRole base = OrgRole.valueOf(to.base());
		for (Membership m : memberships.findByOrganizationId(org)) {
			if (from.customId().equals(m.getCustomRoleId())) {
				m.setRole(base);
				m.setCustomRoleId(to.customId());
				memberships.save(m);
				User u = users.findById(m.getUserId()).orElse(null);
				AccessAuditEntry a = entry(p, "ROLE_CHANGED", from.name() + " → " + to.name() + " (role deleted)");
				a.setSubjectUserId(m.getUserId());
				a.setSubjectEmail(u == null ? null : u.getEmail());
				audit.save(a);
			}
		}
		memberships.flush();
		// Every open invite, expired ones too, so a renewed invite never points at a deleted role
		for (Invitation i : openInvites(org)) {
			if (from.customId().equals(i.getCustomRoleId())) {
				i.setRole(base.name());
				i.setCustomRoleId(to.customId());
				invitations.save(i);
			}
		}
		invitations.flush();
		membershipAccess.evictOrganization(org);
	}

	private List<Invitation> openInvites(UUID org) {
		return invitations.findByOrganizationIdAndAcceptedAtIsNullAndCancelledAtIsNullOrderByCreatedAtDesc(org);
	}

	private static String describe(Set<String> before, Set<String> after) {
		Map<String, String> labels = new HashMap<>();
		PermissionCatalog.GROUPS.forEach(g -> g.permissions().forEach(x -> labels.put(x.key(), x.label())));
		List<String> parts = new ArrayList<>();
		after.stream().filter(k -> !before.contains(k)).forEach(k -> parts.add("+ " + labels.get(k)));
		before.stream().filter(k -> !after.contains(k)).forEach(k -> parts.add("− " + labels.get(k)));
		return parts.isEmpty() ? "No change" : String.join(", ", parts);
	}

	private void record(UserPrincipal p, String subject, String action, String detail) {
		AccessAuditEntry a = entry(p, action, detail);
		a.setSubjectEmail(subject);
		audit.save(a);
	}

	private AccessAuditEntry entry(UserPrincipal p, String action, String detail) {
		AccessAuditEntry a = new AccessAuditEntry();
		a.setOrganizationId(p.organizationId());
		a.setActorUserId(p.userId());
		a.setActorName(users.findById(p.userId()).map(User::getFullName).orElse(p.email()));
		a.setAction(action);
		a.setDetail(detail);
		return a;
	}

	private static String clean(String v) {
		return v == null || v.isBlank() ? null : v.trim();
	}
}
