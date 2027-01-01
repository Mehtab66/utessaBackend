package com.crm.crm_backend.operations.application;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.crm.application.InsuranceService;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.shared.validation.ContactChecks;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/** The practice's legal groups and its offices. Payer applications and provider files choose from these lists. */
@Service
public class PracticeGroups {

	private static final Set<String> GROUP_FIELDS = Set.of("dba", "taxId", "npi", "taxonomyCode", "medicareNumber", "medicaidNumber", "phone", "fax", "email",
			"contactName", "contactPhone", "street", "suite", "city", "state", "zip", "payStreet", "paySuite", "payCity", "payState", "payZip");
	private static final Set<String> LOCATION_FIELDS = Set.of("street", "suite", "city", "state", "zip", "phone", "fax", "email", "accessible", "languages",
			"monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday");

	public record GroupRequest(String name, Map<String, Object> vals, Boolean active) {
	}

	public record GroupResponse(UUID id, String name, Map<String, Object> vals, boolean active, int locations, int enrollments) {
	}

	public record LocationRequest(String name, UUID groupId, Map<String, Object> vals, Boolean active) {
	}

	public record LocationResponse(UUID id, String name, UUID groupId, String groupName, Map<String, Object> vals, boolean active, int providers) {
	}

	private final OpsSupport ops;
	private final JdbcTemplate jdbc;
	private final ObjectMapper json;

	public PracticeGroups(OpsSupport ops, JdbcTemplate jdbc, ObjectMapper json) {
		this.ops = ops;
		this.jdbc = jdbc;
		this.json = json;
	}

	/* ── Groups ─────────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<GroupResponse> groups(UserPrincipal p) {
		ops.require(p, OpsSupport.CREDS);
		return jdbc.query("""
				SELECT g.*, (SELECT COUNT(*) FROM ops_locations l WHERE l.group_id = g.id) AS locations,
				  (SELECT COUNT(*) FROM ops_payer_enrollments e WHERE e.group_id = g.id) AS enrollments
				FROM ops_groups g WHERE g.organization_id = ? ORDER BY g.active DESC, LOWER(g.name)
				""", (rs, i) -> new GroupResponse(rs.getObject("id", UUID.class), rs.getString("name"), read(rs.getString("vals")), rs.getBoolean("active"),
				rs.getInt("locations"), rs.getInt("enrollments")), ops.orgId());
	}

	@Transactional
	public GroupResponse saveGroup(UserPrincipal p, UUID id, GroupRequest r) {
		ops.require(p, OpsSupport.CREDS);
		String name = name(r.name(), "Enter the legal name of the group.");
		Map<String, Object> vals = clean(r.vals(), GROUP_FIELDS);
		checkContacts(vals, false);
		if (vals.containsKey("taxId")) {
			String taxErr = ContactChecks.taxIdError(String.valueOf(vals.get("taxId")), false, "Tax ID");
			if (!taxErr.isEmpty()) {
				throw ApiException.badRequest(taxErr);
			}
			String tax = digits(vals.get("taxId"));
			vals.put("taxId", tax.substring(0, 2) + "-" + tax.substring(2));
		}
		String npi = digits(vals.get("npi"));
		if (vals.containsKey("npi")) {
			if (!InsuranceService.validNpi(npi)) {
				throw ApiException.badRequest("This group NPI is not valid. Check the number.");
			}
			vals.put("npi", npi);
		}
		UUID saved = id == null ? UUID.randomUUID() : id;
		boolean active = !Boolean.FALSE.equals(r.active());
		try {
			if (id == null) {
				jdbc.update("INSERT INTO ops_groups (id, organization_id, name, vals, active) VALUES (?, ?, ?, ?::jsonb, ?)", saved, ops.orgId(), name, write(vals), active);
			} else if (jdbc.update("UPDATE ops_groups SET name = ?, vals = ?::jsonb, active = ?, updated_at = NOW() WHERE id = ? AND organization_id = ?",
					name, write(vals), active, id, ops.orgId()) == 0) {
				throw ApiException.notFound("Group not found.");
			}
		} catch (DuplicateKeyException ex) {
			throw ApiException.conflict("You already have a group with this name.");
		}
		// Payer applications show the group's name
		jdbc.update("UPDATE ops_payer_enrollments SET group_info = ? WHERE group_id = ? AND organization_id = ?", name, saved, ops.orgId());
		return groups(p).stream().filter(g -> g.id().equals(saved)).findFirst().orElseThrow();
	}

	@Transactional
	public void deleteGroup(UserPrincipal p, UUID id) {
		GroupResponse g = groups(p).stream().filter(x -> x.id().equals(id)).findFirst().orElseThrow(() -> ApiException.notFound("Group not found."));
		if (g.locations() + g.enrollments() > 0) {
			throw ApiException.conflict(g.name() + " is used by " + g.locations() + " locations and " + g.enrollments() + " payer applications. Mark it as not active instead.");
		}
		jdbc.update("DELETE FROM ops_groups WHERE id = ? AND organization_id = ?", id, ops.orgId());
	}

	/** The name of a group of this practice. A new choice must be active. */
	String groupName(UUID id, boolean mustBeActive) {
		return jdbc.query("SELECT name, active FROM ops_groups WHERE id = ? AND organization_id = ?", (rs, i) -> {
			if (mustBeActive && !rs.getBoolean("active")) {
				throw ApiException.badRequest("This group is not active. Choose another one.");
			}
			return rs.getString("name");
		}, id, ops.orgId()).stream().findFirst().orElseThrow(() -> ApiException.badRequest("Choose a group from the list."));
	}

	/* ── Locations ──────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<LocationResponse> locations(UserPrincipal p) {
		ops.require(p, OpsSupport.CREDS);
		return allLocations(ops.orgId());
	}

	List<LocationResponse> allLocations(UUID org) {
		return jdbc.query("""
				SELECT l.*, g.name AS group_name, (SELECT COUNT(*) FROM ops_provider_locations x WHERE x.location_id = l.id) AS providers
				FROM ops_locations l LEFT JOIN ops_groups g ON g.id = l.group_id WHERE l.organization_id = ? ORDER BY l.active DESC, LOWER(l.name)
				""", (rs, i) -> new LocationResponse(rs.getObject("id", UUID.class), rs.getString("name"), rs.getObject("group_id", UUID.class),
				rs.getString("group_name"), read(rs.getString("vals")), rs.getBoolean("active"), rs.getInt("providers")), org);
	}

	@Transactional
	public LocationResponse saveLocation(UserPrincipal p, UUID id, LocationRequest r) {
		ops.require(p, OpsSupport.CREDS);
		String name = name(r.name(), "Enter a name for the location.");
		Map<String, Object> vals = clean(r.vals(), LOCATION_FIELDS);
		for (String f : List.of("street", "city", "state", "zip")) {
			if (!vals.containsKey(f)) {
				throw ApiException.badRequest("Enter the full address: street, city, state and ZIP.");
			}
		}
		checkContacts(vals, true);
		if (r.groupId() != null) {
			groupName(r.groupId(), false);
		}
		UUID saved = id == null ? UUID.randomUUID() : id;
		boolean active = !Boolean.FALSE.equals(r.active());
		try {
			if (id == null) {
				jdbc.update("INSERT INTO ops_locations (id, organization_id, group_id, name, vals, active) VALUES (?, ?, ?, ?, ?::jsonb, ?)",
						saved, ops.orgId(), r.groupId(), name, write(vals), active);
			} else if (jdbc.update("UPDATE ops_locations SET group_id = ?, name = ?, vals = ?::jsonb, active = ?, updated_at = NOW() WHERE id = ? AND organization_id = ?",
					r.groupId(), name, write(vals), active, id, ops.orgId()) == 0) {
				throw ApiException.notFound("Location not found.");
			}
		} catch (DuplicateKeyException ex) {
			throw ApiException.conflict("You already have a location with this name.");
		}
		return locations(p).stream().filter(l -> l.id().equals(saved)).findFirst().orElseThrow();
	}

	@Transactional
	public void deleteLocation(UserPrincipal p, UUID id) {
		LocationResponse l = locations(p).stream().filter(x -> x.id().equals(id)).findFirst().orElseThrow(() -> ApiException.notFound("Location not found."));
		if (l.providers() > 0) {
			throw ApiException.conflict(l.name() + " is used by " + l.providers() + (l.providers() == 1 ? " provider" : " providers") + ". Mark it as not active instead.");
		}
		jdbc.update("DELETE FROM ops_locations WHERE id = ? AND organization_id = ?", id, ops.orgId());
	}

	/* ── helpers ────────────────────────────────────────────────────── */

	private static String name(String v, String message) {
		String n = OpsSupport.clean(v);
		if (n == null) {
			throw ApiException.badRequest(message);
		}
		if (n.length() > 200) {
			throw ApiException.badRequest("The name is too long.");
		}
		return n;
	}

	private static String digits(Object v) {
		return v == null ? "" : v.toString().replaceAll("\\D", "");
	}

	/** Only known fields, trimmed, without empty ones. */
	static Map<String, Object> clean(Map<String, Object> vals, Set<String> allowed) {
		Map<String, Object> out = new LinkedHashMap<>();
		for (Map.Entry<String, Object> e : vals == null ? Map.<String, Object>of().entrySet() : vals.entrySet()) {
			Object v = e.getValue();
			if (!allowed.contains(e.getKey()) || v == null || v.toString().isBlank()) {
				continue;
			}
			int max = maxLen(e.getKey());
			if (v.toString().length() > max) {
				throw ApiException.badRequest(label(e.getKey()) + " can be at most " + max + " characters.");
			}
			out.put(e.getKey(), v instanceof Boolean ? v : v.toString().trim());
		}
		return out;
	}

	private static void checkContacts(Map<String, Object> vals, boolean zipRequired) {
		reject(ContactChecks.zipError(str(vals.get("zip")), zipRequired, "ZIP"));
		reject(ContactChecks.zipError(str(vals.get("payZip")), false, "Payment ZIP"));
		reject(ContactChecks.phoneError(str(vals.get("phone")), false, "Phone", false));
		reject(ContactChecks.phoneError(str(vals.get("fax")), false, "Fax", false));
		reject(ContactChecks.phoneError(str(vals.get("contactPhone")), false, "Contact phone", false));
		reject(ContactChecks.emailError(str(vals.get("email")), false, "Email"));
		reject(ContactChecks.stateError(str(vals.get("state")), zipRequired, "State"));
		reject(ContactChecks.stateError(str(vals.get("payState")), false, "Payment state"));
	}

	private static void reject(String error) {
		if (error != null && !error.isEmpty()) {
			throw ApiException.badRequest(error);
		}
	}

	private static String str(Object v) {
		return v == null ? "" : v.toString();
	}

	private static int maxLen(String key) {
		return switch (key) {
			case "zip", "payZip" -> 10;
			case "phone", "fax", "contactPhone" -> 30;
			case "email" -> 254;
			case "taxId", "npi" -> 12;
			case "state", "payState" -> 2;
			case "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday" -> 11;
			default -> 200;
		};
	}

	private static String label(String key) {
		return switch (key) {
			case "taxId" -> "Tax ID";
			case "npi" -> "NPI";
			case "zip" -> "ZIP";
			case "payZip" -> "Payment ZIP";
			case "contactPhone" -> "Contact phone";
			case "contactName" -> "Credentialing contact";
			case "payStreet" -> "Payment street";
			case "paySuite" -> "Payment suite";
			case "payCity" -> "Payment city";
			case "payState" -> "Payment state";
			default -> key.substring(0, 1).toUpperCase() + key.substring(1);
		};
	}

	private Map<String, Object> read(String v) {
		try {
			return json.readValue(v, new TypeReference<>() {
			});
		} catch (JsonProcessingException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private String write(Object v) {
		try {
			return json.writeValueAsString(v);
		} catch (JsonProcessingException ex) {
			throw new IllegalStateException(ex);
		}
	}
}
