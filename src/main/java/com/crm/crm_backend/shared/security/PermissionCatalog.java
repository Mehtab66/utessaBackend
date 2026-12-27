package com.crm.crm_backend.shared.security;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Every permission a practice role can hold, and the built-in default for each role.
 *
 * <p>Strict role-based access: a person's access comes only from their role. A practice owner or
 * admin can change which pages each role may use (the "editable" permissions); everything else is
 * fixed. The owner always has every permission. The frontend reads this catalog from the API, so
 * the two sides never drift apart.</p>
 */
public final class PermissionCatalog {

	private PermissionCatalog() {
	}

	public record Permission(String key, String label, String note) {
	}

	public record Group(String module, String label, List<Permission> permissions) {
	}

	/** CRM page permissions (each CRM page checks its own key). */
	public static final List<String> CRM_PAGES = List.of(
			"crmdash", "calls", "patients", "recalls", "referrals", "opportunities", "appointments", "crmtasks");

	/** Pages and rights an owner can turn on or off per role, grouped as on the settings screen. */
	public static final List<Group> GROUPS = List.of(
			new Group("crm", "Patient Access", List.of(
					new Permission("crmdash", "Dashboard and targets", null),
					new Permission("calls", "Calls, phone and call analytics", null),
					new Permission("patients", "Patients and patient leads", "Leads and patients are one record"),
					new Permission("recalls", "No-shows and cancellations", null),
					new Permission("referrals", "Referrals and referral partners", null),
					new Permission("opportunities", "Opportunities", null),
					new Permission("appointments", "Appointments", "Can search patient names to book"),
					new Permission("crmtasks", "Tasks", null))),
			new Group("ops", "Operations", List.of(
					new Permission("creds", "Providers and credentialing", null),
					new Permission("disclosures", "Read providers' disclosure answers", "Private yes and no answers about claims, sanctions and convictions. Every view is recorded. Also needs Providers and credentialing."),
					new Permission("staff", "Staff and onboarding", null),
					new Permission("vendors", "Vendors and vendor invoices", null),
					new Permission("docvault", "Document vault", null),
					new Permission("resources", "Resources", null),
					new Permission("training", "Training", null),
					new Permission("inventory", "Inventory", null))),
			new Group("tc", "Time clock", List.of(
					new Permission("timeclock", "Clock in and out, own timesheet and time off", null),
					new Permission("tcadmin", "Approve timesheets, team board and payroll", null))),
			new Group("pm", "Projects", List.of(
					new Permission("projects", "Projects and tasks", "See every project, add and work on tasks"),
					new Permission("pmadmin", "Create and delete projects, statuses and templates", null))),
			new Group("mkt", "Marketing", List.of(
					new Permission("email", "Campaigns, audiences, consent and automations", "Email and text campaigns to patients and leads"),
					new Permission("reviews", "Review requests", "Ask patients for reviews and follow up on low ratings"),
					new Permission("leads", "Provider outreach", null),
					new Permission("cms", "NPI provider search", null),
					new Permission("social", "Social posts", null),
					new Permission("agents", "AI agents", null),
					new Permission("mktadmin", "Marketing settings, opt-out overrides and audit trail", null))),
			new Group(null, "Admin rights", List.of(
					new Permission("crmadmin", "Patient Access settings, targets, integrations and deletes", null),
					new Permission("incidents", "Review incident reports", "See every report, assign follow-up and close them. Anyone can file a report."))));

	/** Every role always has these (home, inbox, workspace, My profile). */
	public static final Set<String> ALWAYS = Set.of("dash", "inbox");

	/** Kept for owner and admin only; nobody can give or take them on the settings screen. */
	public static final Set<String> OWNER_ADMIN_ONLY = Set.of(
			"settings", "billing", "team", "access", "setup", "voip", "mail", "mobile", "brand");

	public static final Set<String> EDITABLE;

	static {
		Set<String> keys = new LinkedHashSet<>();
		GROUPS.forEach(g -> g.permissions().forEach(p -> keys.add(p.key())));
		EDITABLE = Set.copyOf(keys);
	}

	public static final List<String> ROLES = List.of(
			"OWNER", "ADMIN", "MANAGER", "FRONT", "CLINICAL", "PROVIDER", "BILLING", "OUTREACH", "HR", "MEMBER");

	private static final Set<String> OPS_ALL = Set.of("creds", "staff", "vendors", "docvault", "resources", "training", "inventory");
	private static final Set<String> MKT_ALL = Set.of("leads", "cms", "email", "reviews", "social", "agents");

	/** Built-in defaults: the editable part of each role, as Utessa shipped it. */
	private static final Map<String, Set<String>> DEFAULTS = new LinkedHashMap<>();

	static {
		DEFAULTS.put("OWNER", EDITABLE);
		DEFAULTS.put("ADMIN", EDITABLE);
		DEFAULTS.put("MANAGER", union(CRM_PAGES, OPS_ALL, MKT_ALL, Set.of("timeclock", "tcadmin", "crmadmin", "mktadmin", "projects", "pmadmin", "incidents")));
		DEFAULTS.put("FRONT", union(CRM_PAGES, Set.of("resources", "training", "inventory", "timeclock", "reviews", "projects")));
		DEFAULTS.put("CLINICAL", union(CRM_PAGES, Set.of("resources", "training", "inventory", "timeclock", "projects")));
		DEFAULTS.put("PROVIDER", union(CRM_PAGES, Set.of("resources", "training", "inventory", "timeclock", "projects")));
		DEFAULTS.put("BILLING", Set.of("resources", "training", "inventory", "timeclock", "projects"));
		DEFAULTS.put("OUTREACH", union(MKT_ALL, Set.of("resources", "training", "inventory", "timeclock", "projects")));
		DEFAULTS.put("HR", Set.of("creds", "staff", "docvault", "resources", "training", "inventory", "timeclock", "tcadmin", "projects", "incidents"));
		DEFAULTS.put("MEMBER", Set.of("resources", "training", "inventory", "timeclock", "projects"));
	}

	@SafeVarargs
	private static Set<String> union(java.util.Collection<String>... parts) {
		Set<String> s = new LinkedHashSet<>();
		for (java.util.Collection<String> p : parts) {
			s.addAll(p);
		}
		return Set.copyOf(s);
	}

	public static boolean isRole(String role) {
		return role != null && ROLES.contains(role);
	}

	/** The editable permissions a role has by default. */
	public static Set<String> defaultEditable(String role) {
		return DEFAULTS.getOrDefault(role, DEFAULTS.get("MEMBER"));
	}

	/** Full permission set from a role's editable part: adds the always-on and owner/admin-only keys. */
	public static Set<String> effective(String role, Set<String> editable) {
		Set<String> s = new LinkedHashSet<>(ALWAYS);
		if ("OWNER".equals(role)) {
			s.addAll(EDITABLE);
		} else {
			editable.stream().filter(EDITABLE::contains).forEach(s::add);
		}
		if ("OWNER".equals(role) || "ADMIN".equals(role)) {
			s.addAll(OWNER_ADMIN_ONLY);
		}
		return Set.copyOf(s);
	}

	public static Set<String> defaults(String role) {
		return effective(role, defaultEditable(role));
	}
}
