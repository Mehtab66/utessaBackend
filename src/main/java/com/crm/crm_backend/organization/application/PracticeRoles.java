package com.crm.crm_backend.organization.application;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.crm.crm_backend.organization.domain.OrgRole;
import com.crm.crm_backend.organization.domain.PracticeRole;
import com.crm.crm_backend.organization.infrastructure.PracticeRoleRepository;
import com.crm.crm_backend.shared.security.PermissionCatalog;

/**
 * A practice's role list: the built-in roles (with the practice's own name, description, icon,
 * order and hidden setting) and the roles the practice added, in one ordered list.
 *
 * <p>Every role has a key. A built-in role's key is its name (FRONT, PROVIDER…); a role the practice
 * added uses its id. A person on an added role keeps MEMBER as their built-in role, so every fixed
 * rule (owner and admin rights, own-timesheet approval) keeps working; their pages come from the
 * added role.</p>
 */
@Service
public class PracticeRoles {

	/** Icons a role can use (the same icon set as profile folders, plus a few people icons). */
	public static final Set<String> ICONS = Set.of("shield", "settings", "building", "phone", "heartUser", "stethoscope",
			"creditCard", "megaphone", "users", "user", "calendar", "clock", "checkSquare", "chart", "pulse", "lock",
			"star", "bookmark");

	private static final Map<String, String[]> DEFAULTS = new HashMap<>();

	static {
		DEFAULTS.put("OWNER", new String[] {"Owner", "Full access to everything. Can't be changed.", "shield"});
		DEFAULTS.put("ADMIN", new String[] {"Admin", "Everything, plus team, billing and practice settings.", "settings"});
		DEFAULTS.put("MANAGER", new String[] {"Office manager", "Runs the office day to day.", "building"});
		DEFAULTS.put("FRONT", new String[] {"Front desk", "Check-in, scheduling and patient contact.", "phone"});
		DEFAULTS.put("CLINICAL", new String[] {"Clinical staff", "Nurses and medical assistants.", "heartUser"});
		DEFAULTS.put("PROVIDER", new String[] {"Provider", "Doctors and other clinicians.", "stethoscope"});
		DEFAULTS.put("BILLING", new String[] {"Billing", "Invoices, payments and claims.", "creditCard"});
		DEFAULTS.put("OUTREACH", new String[] {"Outreach", "Marketing and provider leads.", "megaphone"});
		DEFAULTS.put("HR", new String[] {"HR / staff admin", "Staff files, credentials and time clock.", "users"});
		DEFAULTS.put("MEMBER", new String[] {"Team member", "Basic workspace only.", "user"});
	}

	/** One role as the practice sees it. base is the built-in role underneath (MEMBER for an added role). */
	public record RoleInfo(String key, boolean builtIn, String base, UUID customId, String name, String description,
			String icon, boolean hidden, int order) {

		public boolean locked() {
			return "OWNER".equals(key);
		}
	}

	private final PracticeRoleRepository repository;

	public PracticeRoles(PracticeRoleRepository repository) {
		this.repository = repository;
	}

	public static String defaultName(String builtIn) {
		String[] d = DEFAULTS.get(builtIn);
		return d == null ? "Team member" : d[0];
	}

	public static String defaultDescription(String builtIn) {
		String[] d = DEFAULTS.get(builtIn);
		return d == null ? null : d[1];
	}

	public static String defaultIcon(String builtIn) {
		String[] d = DEFAULTS.get(builtIn);
		return d == null ? "user" : d[2];
	}

	/** Default position of a built-in role (added roles go after them unless moved). */
	public static int defaultOrder(String builtIn) {
		return PermissionCatalog.ROLES.indexOf(builtIn) * 10;
	}

	/** The key of a membership or invite: the added role's id, else the built-in role name. */
	public static String keyOf(String builtIn, UUID customId) {
		return customId != null ? customId.toString() : builtIn;
	}

	public static String keyOf(OrgRole role, UUID customId) {
		return keyOf(role == null ? "MEMBER" : role.name(), customId);
	}

	/** The practice's whole role list, in its order. */
	public List<RoleInfo> list(UUID orgId) {
		List<PracticeRole> rows = repository.findByOrganizationId(orgId);
		Map<String, PracticeRole> builtInRows = new HashMap<>();
		List<RoleInfo> out = new ArrayList<>();
		for (PracticeRole r : rows) {
			if (r.isBuiltIn()) {
				builtInRows.put(r.getBuiltinRole(), r);
			} else {
				out.add(new RoleInfo(r.getId().toString(), false, "MEMBER", r.getId(), r.getName(), r.getDescription(),
						r.getIcon() == null ? "user" : r.getIcon(), r.isHidden(), r.getSortOrder()));
			}
		}
		for (String role : PermissionCatalog.ROLES) {
			PracticeRole r = builtInRows.get(role);
			boolean owner = "OWNER".equals(role);
			out.add(new RoleInfo(role, true, role, null,
					r == null || owner || blank(r.getName()) ? defaultName(role) : r.getName(),
					r == null || r.getDescription() == null ? defaultDescription(role) : r.getDescription(),
					r == null || blank(r.getIcon()) ? defaultIcon(role) : r.getIcon(),
					r != null && !owner && r.isHidden(),
					r == null ? defaultOrder(role) : r.getSortOrder()));
		}
		out.sort(Comparator.comparingInt(RoleInfo::order).thenComparing(i -> i.builtIn() ? 0 : 1));
		return out;
	}

	public Optional<RoleInfo> find(UUID orgId, String key) {
		if (key == null || key.isBlank()) {
			return Optional.empty();
		}
		String k = key.trim();
		String upper = k.toUpperCase(Locale.ROOT);
		return list(orgId).stream()
				.filter(i -> i.builtIn() ? i.key().equals(upper) : i.key().equalsIgnoreCase(k))
				.findFirst();
	}

	/** The name the practice shows for a role key ("Team member" when the key is unknown). */
	public String label(UUID orgId, String key) {
		return find(orgId, key).map(RoleInfo::name).orElse(defaultName(key));
	}

	/** Names by key, for labelling many rows at once. */
	public Map<String, String> labels(UUID orgId) {
		Map<String, String> m = new HashMap<>();
		list(orgId).forEach(i -> m.put(i.key(), i.name()));
		return m;
	}

	private static boolean blank(String s) {
		return s == null || s.isBlank();
	}
}
