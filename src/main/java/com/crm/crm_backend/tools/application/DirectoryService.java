package com.crm.crm_backend.tools.application;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * One phone and fax book for the practice. Outside contacts (labs, pharmacies, hospitals, payers…) are
 * kept here; staff, providers, vendors and referral partners are read from their own records, each only
 * for people whose role can open those records (colleagues' work contacts are open to everyone).
 */
@Service
public class DirectoryService {

	public static final Set<String> CATEGORIES = Set.of("LAB", "PHARMACY", "HOSPITAL", "IMAGING", "PAYER", "SPECIALIST",
			"HOME_HEALTH", "DME", "INTERPRETER", "GOVERNMENT", "OTHER");

	/** One line in the directory. source: CUSTOM, STAFF, PROVIDER, VENDOR or PARTNER; link opens the record. */
	public record Entry(String id, String source, String category, String name, String detail, String contactName,
			String phone, String fax, String email, String website, String address, String hours, String notes,
			boolean favorite, boolean editable, String link) {
	}

	public record ContactRequest(String name, String category, String contactName, String phone, String fax, String email,
			String website, String street, String city, String state, String zip, String hours, String notes, Boolean favorite) {
	}

	public record Contact(UUID id, String name, String category, String contactName, String phone, String fax, String email,
			String website, String street, String city, String state, String zip, String hours, String notes, boolean favorite,
			String createdByName, Instant updatedAt) {
	}

	private final JdbcTemplate jdbc;

	public DirectoryService(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	@Transactional(readOnly = true)
	public List<Entry> list(UserPrincipal p) {
		UUID org = p.organizationId();
		boolean admin = RoleGuard.has(p, "settings");
		List<Entry> out = new ArrayList<>();
		jdbc.query("SELECT * FROM directory_contacts WHERE organization_id = ?", rs -> {
			out.add(new Entry("c:" + rs.getString("id"), "CUSTOM", rs.getString("category"), rs.getString("name"), null,
					rs.getString("contact_name"), rs.getString("phone"), rs.getString("fax"), rs.getString("email"),
					rs.getString("website"), address(rs.getString("street"), rs.getString("city"), rs.getString("state"), rs.getString("zip")),
					rs.getString("hours"), rs.getString("notes"), rs.getBoolean("favorite"),
					admin || p.userId().toString().equals(rs.getString("created_by")), null));
		}, org);
		boolean staffPerm = RoleGuard.has(p, "staff");
		boolean credsPerm = RoleGuard.has(p, "creds");
		// Colleagues: work phone and work email only (never home, mobile or personal email)
		jdbc.query("SELECT id, first_name, last_name, preferred_name, job_title, department, is_provider, email, work_phone, phone "
				+ "FROM staff_members WHERE organization_id = ? AND COALESCE(status, 'ACTIVE') NOT IN ('SUSPENDED', 'INACTIVE')", rs -> {
			boolean provider = rs.getBoolean("is_provider");
			String first = rs.getString("preferred_name") != null && !rs.getString("preferred_name").isBlank()
					? rs.getString("preferred_name") : rs.getString("first_name");
			String detail = join(" · ", rs.getString("job_title"), rs.getString("department"));
			String work = rs.getString("work_phone") != null && !rs.getString("work_phone").isBlank() ? rs.getString("work_phone") : rs.getString("phone");
			boolean canOpen = provider ? credsPerm : staffPerm;
			out.add(new Entry((provider ? "p:" : "s:") + rs.getString("id"), provider ? "PROVIDER" : "STAFF", provider ? "PROVIDER" : "STAFF",
					join(" ", first, rs.getString("last_name")), detail, null, work, null, rs.getString("email"), null, null, null, null,
					false, false, canOpen ? (provider ? "/app/providers/" : "/app/staff/") + rs.getString("id") : null));
		}, org);
		if (RoleGuard.has(p, "vendors")) {
			jdbc.query("SELECT id, name, category, specialty, contact_name, contact_role, phone, email, website FROM vendors "
					+ "WHERE organization_id = ? AND COALESCE(active, TRUE)", rs -> {
				out.add(new Entry("v:" + rs.getString("id"), "VENDOR", "VENDOR", rs.getString("name"),
						join(" · ", rs.getString("category"), rs.getString("specialty")),
						join(", ", rs.getString("contact_name"), rs.getString("contact_role")), rs.getString("phone"), null,
						rs.getString("email"), rs.getString("website"), null, null, null, false, false, "/app/vendors/" + rs.getString("id")));
			}, org);
		}
		if (RoleGuard.has(p, "referrals")) {
			jdbc.query("SELECT id, name, partner_type, specialty, contact_name, phone, fax, email, street, city, state, zip "
					+ "FROM crm_referral_partners WHERE organization_id = ?", rs -> {
				out.add(new Entry("r:" + rs.getString("id"), "PARTNER", "PARTNER", rs.getString("name"),
						join(" · ", pretty(rs.getString("partner_type")), rs.getString("specialty")), rs.getString("contact_name"),
						rs.getString("phone"), rs.getString("fax"), rs.getString("email"), null,
						address(rs.getString("street"), rs.getString("city"), rs.getString("state"), rs.getString("zip")), null, null,
						false, false, "/app/crm/referrals?tab=partners"));
			}, org);
		}
		out.sort(Comparator.comparing((Entry e) -> !e.favorite()).thenComparing(e -> e.name() == null ? "" : e.name().toLowerCase(Locale.ROOT)));
		return out;
	}

	@Transactional(readOnly = true)
	public Contact get(UserPrincipal p, UUID id) {
		List<Contact> rows = jdbc.query("SELECT * FROM directory_contacts WHERE id = ? AND organization_id = ?",
				(rs, i) -> new Contact(UUID.fromString(rs.getString("id")), rs.getString("name"), rs.getString("category"),
						rs.getString("contact_name"), rs.getString("phone"), rs.getString("fax"), rs.getString("email"),
						rs.getString("website"), rs.getString("street"), rs.getString("city"), rs.getString("state"),
						rs.getString("zip"), rs.getString("hours"), rs.getString("notes"), rs.getBoolean("favorite"),
						rs.getString("created_by_name"), rs.getTimestamp("updated_at").toInstant()),
				id, p.organizationId());
		if (rows.isEmpty()) {
			throw ApiException.notFound("This contact isn't in your directory.");
		}
		return rows.get(0);
	}

	/** Anyone in the practice can add a contact. */
	@Transactional
	public Contact create(UserPrincipal p, ContactRequest r) {
		validate(r);
		UUID id = UUID.randomUUID();
		String who = jdbc.queryForList("SELECT full_name FROM users WHERE id = ?", String.class, p.userId()).stream().findFirst().orElse(null);
		jdbc.update("INSERT INTO directory_contacts (id, organization_id, name, category, contact_name, phone, fax, email, website, "
				+ "street, city, state, zip, hours, notes, favorite, created_by, created_by_name) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
				id, p.organizationId(), r.name().strip(), r.category(), clean(r.contactName(), 150), clean(r.phone(), 50), clean(r.fax(), 50),
				clean(r.email(), 200), clean(r.website(), 300), clean(r.street(), 255), clean(r.city(), 100), clean(r.state(), 50),
				clean(r.zip(), 20), clean(r.hours(), 200), clean(r.notes(), 4000), Boolean.TRUE.equals(r.favorite()), p.userId(), who);
		return get(p, id);
	}

	/** The person who added it, or an owner or admin, can change or remove it. */
	@Transactional
	public Contact update(UserPrincipal p, UUID id, ContactRequest r) {
		mustEdit(p, id);
		validate(r);
		jdbc.update("UPDATE directory_contacts SET name = ?, category = ?, contact_name = ?, phone = ?, fax = ?, email = ?, website = ?, "
				+ "street = ?, city = ?, state = ?, zip = ?, hours = ?, notes = ?, favorite = ?, updated_at = ? WHERE id = ? AND organization_id = ?",
				r.name().strip(), r.category(), clean(r.contactName(), 150), clean(r.phone(), 50), clean(r.fax(), 50), clean(r.email(), 200),
				clean(r.website(), 300), clean(r.street(), 255), clean(r.city(), 100), clean(r.state(), 50), clean(r.zip(), 20),
				clean(r.hours(), 200), clean(r.notes(), 4000), Boolean.TRUE.equals(r.favorite()), Timestamp.from(Instant.now()), id,
				p.organizationId());
		return get(p, id);
	}

	@Transactional
	public void delete(UserPrincipal p, UUID id) {
		mustEdit(p, id);
		jdbc.update("DELETE FROM directory_contacts WHERE id = ? AND organization_id = ?", id, p.organizationId());
	}

	private void mustEdit(UserPrincipal p, UUID id) {
		List<String> by = jdbc.queryForList("SELECT CAST(created_by AS VARCHAR) FROM directory_contacts WHERE id = ? AND organization_id = ?",
				String.class, id, p.organizationId());
		if (by.isEmpty()) {
			throw ApiException.notFound("This contact isn't in your directory.");
		}
		if (!RoleGuard.has(p, "settings") && !p.userId().toString().equals(by.get(0))) {
			throw ApiException.forbidden("Only the person who added this contact, or an owner or admin, can change it.");
		}
	}

	private static void validate(ContactRequest r) {
		if (r == null || r.name() == null || r.name().isBlank()) {
			throw ApiException.badRequest("Enter a name.");
		}
		if (r.name().strip().length() > 200) {
			throw ApiException.badRequest("The name is too long.");
		}
		if (r.category() == null || !CATEGORIES.contains(r.category())) {
			throw ApiException.badRequest("Choose a type.");
		}
		if (blank(r.phone()) && blank(r.fax()) && blank(r.email())) {
			throw ApiException.badRequest("Enter a phone, fax or email.");
		}
	}

	private static boolean blank(String v) {
		return v == null || v.isBlank();
	}

	private static String clean(String v, int max) {
		if (v == null || v.isBlank()) {
			return null;
		}
		String s = v.strip();
		return s.length() > max ? s.substring(0, max) : s;
	}

	private static String join(String sep, String... parts) {
		StringBuilder b = new StringBuilder();
		for (String s : parts) {
			if (s != null && !s.isBlank()) {
				if (b.length() > 0) {
					b.append(sep);
				}
				b.append(s.strip());
			}
		}
		return b.length() == 0 ? null : b.toString();
	}

	private static String address(String street, String city, String state, String zip) {
		return join(", ", street, city, join(" ", state, zip));
	}

	private static String pretty(String v) {
		if (v == null || v.isBlank()) {
			return null;
		}
		String s = v.replace('_', ' ').toLowerCase(Locale.ROOT);
		return Character.toUpperCase(s.charAt(0)) + s.substring(1);
	}
}
