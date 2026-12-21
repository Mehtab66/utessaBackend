package com.crm.crm_backend.tablelayout;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.operations.infrastructure.TrackerTabRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Which columns a list table shows, one set per practice. Everyone who can open the table sees the
 * same columns; only owners and admins change them. Only column keys are stored: what each column
 * shows (and who may see it) stays with the page, so a saved layout can never reveal data a role can't see.
 */
@Service
public class TableLayoutService {

	/** Each table and the page permission needed to open it ("a|b": either one). Add a table here to give it saved columns. */
	static final Map<String, String> TABLES = Map.ofEntries(
			// Operations
			Map.entry("providers", "creds"),
			Map.entry("compliance", "creds"),
			Map.entry("payers", "creds"),
			Map.entry("privileges", "creds"),
			Map.entry("staff", "staff"),
			Map.entry("vendors", "vendors"),
			Map.entry("vendor-invoices", "vendors"),
			Map.entry("docvault", "docvault"),
			Map.entry("inventory-supplies", "inventory"),
			Map.entry("inventory-equipment", "inventory"),
			Map.entry("inventory-requests", "inventory"),
			// CRM
			Map.entry("patients", "patients"),
			Map.entry("patient-leads", "patients"),
			Map.entry("opportunities", "opportunities"),
			Map.entry("appointments", "appointments"),
			Map.entry("crm-tasks", "crmtasks"),
			Map.entry("referrals", "referrals"),
			Map.entry("referrals-outgoing", "referrals"),
			Map.entry("referrals-incoming", "referrals"),
			Map.entry("referral-partners", "referrals"),
			Map.entry("faxes-received", "calls|referrals"),
			Map.entry("faxes-sent", "calls|referrals"),
			Map.entry("recalls", "recalls"),
			// Time clock
			Map.entry("tc-payroll", "tcadmin"));

	/** Owner and admin. */
	static final String EDIT_PERM = "settings";
	private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_.-]{1,60}");
	private static final int MAX_COLUMNS = 60;

	/** columns is null when the practice uses the page's standard columns. */
	public record LayoutView(String table, List<String> columns, boolean canEdit) {
	}

	static final String TRACKER_PREFIX = "tracker-";

	private final TableLayoutRepository repository;
	private final TrackerTabRepository trackers;

	public TableLayoutService(TableLayoutRepository repository, TrackerTabRepository trackers) {
		this.repository = repository;
		this.trackers = trackers;
	}

	@Transactional(readOnly = true)
	public LayoutView get(UserPrincipal p, String table) {
		requireTable(p, table);
		return view(p, table);
	}

	@Transactional
	public LayoutView save(UserPrincipal p, String table, List<String> columns) {
		requireTable(p, table);
		RoleGuard.requireOrgAccess(p, EDIT_PERM);
		List<String> cleaned = clean(columns);
		UUID org = p.organizationId();
		TableLayout row = repository.findByOrganizationIdAndTableKey(org, table).orElseGet(() -> {
			TableLayout n = new TableLayout();
			n.setOrganizationId(org);
			n.setTableKey(table);
			return n;
		});
		row.setColumns(cleaned);
		row.setUpdatedBy(p.userId());
		repository.saveAndFlush(row);
		return view(p, table);
	}

	/** Back to the page's standard columns. */
	@Transactional
	public LayoutView reset(UserPrincipal p, String table) {
		requireTable(p, table);
		RoleGuard.requireOrgAccess(p, EDIT_PERM);
		repository.findByOrganizationIdAndTableKey(p.organizationId(), table).ifPresent(repository::delete);
		repository.flush();
		return view(p, table);
	}

	// ---- Platform admin tables: one set of columns for the whole platform, chosen by super admins ----

	/** Platform admin tables that have saved columns. */
	static final Set<String> PLATFORM_TABLES = Set.of("platform-organizations");

	@Transactional(readOnly = true)
	public LayoutView getPlatform(UserPrincipal p, String table) {
		requirePlatformTable(p, table);
		return platformView(table);
	}

	@Transactional
	public LayoutView savePlatform(UserPrincipal p, String table, List<String> columns) {
		requirePlatformTable(p, table);
		List<String> cleaned = clean(columns);
		TableLayout row = repository.findByOrganizationIdIsNullAndTableKey(table).orElseGet(() -> {
			TableLayout n = new TableLayout();
			n.setTableKey(table);
			return n;
		});
		row.setColumns(cleaned);
		row.setUpdatedBy(p.userId());
		repository.saveAndFlush(row);
		return platformView(table);
	}

	@Transactional
	public LayoutView resetPlatform(UserPrincipal p, String table) {
		requirePlatformTable(p, table);
		repository.findByOrganizationIdIsNullAndTableKey(table).ifPresent(repository::delete);
		repository.flush();
		return platformView(table);
	}

	private LayoutView platformView(String table) {
		List<String> columns = repository.findByOrganizationIdIsNullAndTableKey(table).map(TableLayout::getColumns).orElse(null);
		return new LayoutView(table, columns, true);
	}

	private static void requirePlatformTable(UserPrincipal p, String table) {
		if (p == null || !p.superAdmin()) {
			throw ApiException.forbidden("Super admin access required.");
		}
		if (table == null || !PLATFORM_TABLES.contains(table)) {
			throw ApiException.notFound("Unknown table.");
		}
	}

	private LayoutView view(UserPrincipal p, String table) {
		List<String> columns = repository.findByOrganizationIdAndTableKey(p.organizationId(), table)
				.map(TableLayout::getColumns).orElse(null);
		return new LayoutView(table, columns, RoleGuard.has(p, EDIT_PERM));
	}

	private void requireTable(UserPrincipal p, String table) {
		String perm = table == null ? null : TABLES.containsKey(table) ? TABLES.get(table) : trackerPerm(p, table);
		if (perm == null) {
			throw ApiException.notFound("Unknown table.");
		}
		RoleGuard.requireAny(p, perm.split("\\|"));
	}

	/**
	 * Each tracker has its own table, keyed "tracker-{id}". It follows the tracker's page: provider
	 * trackers need Providers and credentialing, staff trackers need Staff.
	 */
	private String trackerPerm(UserPrincipal p, String table) {
		if (!table.startsWith(TRACKER_PREFIX)) {
			return null;
		}
		UUID id;
		try {
			id = UUID.fromString(table.substring(TRACKER_PREFIX.length()));
		} catch (IllegalArgumentException e) {
			return null;
		}
		return trackers.findByIdAndOrganizationId(id, p.organizationId())
				.map((t) -> "STAFF".equals(t.getScope()) ? "staff" : "creds")
				.orElse(null);
	}

	private static List<String> clean(List<String> columns) {
		if (columns == null || columns.isEmpty()) {
			throw ApiException.badRequest("Choose at least one column.");
		}
		Set<String> out = new LinkedHashSet<>();
		for (String c : columns) {
			if (c == null || !KEY.matcher(c).matches()) {
				throw ApiException.badRequest("Unknown column.");
			}
			out.add(c);
		}
		if (out.size() > MAX_COLUMNS) {
			throw ApiException.badRequest("A table can show up to " + MAX_COLUMNS + " columns.");
		}
		return new ArrayList<>(out);
	}
}
