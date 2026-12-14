package com.crm.crm_backend.tools.application;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Incident reports. Anyone in the practice can report an event (also without their name). People with
 * the "incidents" permission see every report, assign follow-up, record the cause and what was changed,
 * and close it. Reporters see only their own named reports and can add information to them. Reports are
 * compliance records and are never deleted. HIPAA breach and OSHA deadlines are worked out from the dates.
 */
@Service
public class IncidentService {

	public static final String PERM = "incidents";
	static final Set<String> TYPES = Set.of("PATIENT_SAFETY", "FALL", "MEDICATION", "NEEDLESTICK", "STAFF_INJURY", "PRIVACY",
			"EQUIPMENT", "VIOLENCE", "COMPLAINT", "NEAR_MISS", "OTHER");
	static final Set<String> SEVERITIES = Set.of("NONE", "MINOR", "MODERATE", "SEVERE");
	static final Set<String> STATUSES = Set.of("NEW", "REVIEWING", "CLOSED");

	public record ReportRequest(String type, String severity, String title, String description, Instant occurredAt,
			LocalDate discoveredOn, String location, String peopleInvolved, String witnesses, String immediateActions,
			UUID patientId, Boolean anonymous) {
	}

	public record ReviewRequest(String type, String severity, String status, UUID assignedTo, String rootCause,
			String correctiveActions, Boolean oshaRecordable, Boolean hipaaBreach, Integer peopleAffected, LocalDate discoveredOn) {
	}

	public record CommentRequest(String body) {
	}

	public record Deadline(String label, LocalDate due, String note) {
	}

	public record Update(UUID id, String kind, String body, String authorName, Instant createdAt) {
	}

	public record Incident(UUID id, int number, String type, String severity, String status, String title, String description,
			Instant occurredAt, LocalDate discoveredOn, String location, String peopleInvolved, String witnesses,
			String immediateActions, UUID patientId, String patientName, boolean anonymous, String reporterName, boolean yours,
			UUID assignedTo, String assignedName, String rootCause, String correctiveActions, boolean oshaRecordable,
			boolean hipaaBreach, Integer peopleAffected, Instant closedAt, String closedByName, Instant createdAt,
			List<Deadline> deadlines, List<Update> updates) {
	}

	/** One row in the list (no long text). */
	public record Row(UUID id, int number, String type, String severity, String status, String title, Instant occurredAt,
			String location, String reporterName, boolean anonymous, boolean yours, String assignedName, boolean hipaaBreach,
			boolean oshaRecordable, LocalDate nextDeadline, Instant createdAt) {
	}

	public record ListResponse(boolean reviewer, List<Row> rows) {
	}

	/** One bell line for a reviewer. */
	public record Alert(UUID id, int number, String title, String kind, LocalDate due, boolean severe) {
	}

	/** For the bell: new reports and legal deadlines in the next 7 days (or missed). Empty for non-reviewers. */
	@Transactional(readOnly = true)
	public List<Alert> alerts(UserPrincipal p) {
		if (!RoleGuard.has(p, PERM)) {
			return List.of();
		}
		List<Alert> out = new ArrayList<>();
		LocalDate soon = LocalDate.now().plusDays(7);
		for (Row r : list(p).rows()) {
			if ("CLOSED".equals(r.status())) {
				continue;
			}
			if ("NEW".equals(r.status())) {
				out.add(new Alert(r.id(), r.number(), r.title(), "NEW", null, "SEVERE".equals(r.severity())));
			}
			if (r.nextDeadline() != null && !r.nextDeadline().isAfter(soon)) {
				out.add(new Alert(r.id(), r.number(), r.title(), "DEADLINE", r.nextDeadline(), "SEVERE".equals(r.severity())));
			}
		}
		return out;
	}

	private final JdbcTemplate jdbc;

	public IncidentService(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	@Transactional(readOnly = true)
	public ListResponse list(UserPrincipal p) {
		boolean reviewer = RoleGuard.has(p, PERM);
		String sql = "SELECT i.*, a.full_name AS assigned_name FROM incident_reports i LEFT JOIN users a ON a.id = i.assigned_to "
				+ "WHERE i.organization_id = ?" + (reviewer ? "" : " AND i.reported_by = ? AND NOT i.anonymous")
				+ " ORDER BY i.occurred_at DESC";
		RowMapper<Row> map = (rs, n) -> {
			Incident full = shell(rs, p);
			LocalDate next = "CLOSED".equals(full.status()) ? null
					: full.deadlines().stream().map(Deadline::due).filter(Objects::nonNull).min(LocalDate::compareTo).orElse(null);
			return new Row(full.id(), full.number(), full.type(), full.severity(), full.status(), full.title(), full.occurredAt(),
					full.location(), full.reporterName(), full.anonymous(), full.yours(), full.assignedName(), full.hipaaBreach(),
					full.oshaRecordable(), next, full.createdAt());
		};
		List<Row> rows = reviewer ? jdbc.query(sql, map, p.organizationId()) : jdbc.query(sql, map, p.organizationId(), p.userId());
		return new ListResponse(reviewer, rows);
	}

	@Transactional(readOnly = true)
	public Incident get(UserPrincipal p, UUID id) {
		List<Incident> found = jdbc.query("SELECT i.*, a.full_name AS assigned_name FROM incident_reports i "
				+ "LEFT JOIN users a ON a.id = i.assigned_to WHERE i.id = ? AND i.organization_id = ?", (rs, n) -> shell(rs, p), id,
				p.organizationId());
		if (found.isEmpty()) {
			throw ApiException.notFound("This report isn't in your practice.");
		}
		Incident i = found.get(0);
		if (!RoleGuard.has(p, PERM) && !i.yours()) {
			throw ApiException.notFound("This report isn't in your practice.");
		}
		String patientName = null;
		if (i.patientId() != null && (RoleGuard.has(p, "patients") || i.yours())) {
			patientName = jdbc.queryForList("SELECT full_name FROM crm_patients WHERE id = ?", String.class, i.patientId()).stream()
					.findFirst().orElse(null);
		}
		List<Update> updates = jdbc.query("SELECT * FROM incident_updates WHERE incident_id = ? ORDER BY created_at",
				(rs, n) -> new Update(UUID.fromString(rs.getString("id")), rs.getString("kind"), rs.getString("body"),
						rs.getString("author_name"), rs.getTimestamp("created_at").toInstant()), id);
		return new Incident(i.id(), i.number(), i.type(), i.severity(), i.status(), i.title(), i.description(), i.occurredAt(),
				i.discoveredOn(), i.location(), i.peopleInvolved(), i.witnesses(), i.immediateActions(), i.patientId(), patientName,
				i.anonymous(), i.reporterName(), i.yours(), i.assignedTo(), i.assignedName(), i.rootCause(), i.correctiveActions(),
				i.oshaRecordable(), i.hipaaBreach(), i.peopleAffected(), i.closedAt(), i.closedByName(), i.createdAt(), i.deadlines(),
				updates);
	}

	@Transactional
	public Incident report(UserPrincipal p, ReportRequest r) {
		if (r == null) {
			throw ApiException.badRequest("Fill in the report.");
		}
		if (r.type() == null || !TYPES.contains(r.type())) {
			throw ApiException.badRequest("Choose what happened.");
		}
		if (r.severity() == null || !SEVERITIES.contains(r.severity())) {
			throw ApiException.badRequest("Choose how serious it was.");
		}
		String title = clean(r.title(), 200);
		String description = clean(r.description(), 20000);
		if (title == null) {
			throw ApiException.badRequest("Give the report a short title.");
		}
		if (description == null) {
			throw ApiException.badRequest("Describe what happened.");
		}
		if (r.occurredAt() == null) {
			throw ApiException.badRequest("Enter when it happened.");
		}
		if (r.occurredAt().isAfter(Instant.now().plusSeconds(3600))) {
			throw ApiException.badRequest("When it happened can't be in the future.");
		}
		if (r.patientId() != null) {
			RoleGuard.requireOrgAccess(p, "patients");
			Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM crm_patients WHERE id = ? AND organization_id = ?", Integer.class,
					r.patientId(), p.organizationId());
			if (n == null || n == 0) {
				throw ApiException.notFound("This patient isn't in your practice.");
			}
		}
		boolean anonymous = Boolean.TRUE.equals(r.anonymous());
		LocalDate discovered = r.discoveredOn() != null ? r.discoveredOn() : LocalDate.now();
		// Numbers count up per practice; lock the practice row so two reports never get the same number
		jdbc.queryForList("SELECT id FROM organizations WHERE id = ? FOR UPDATE", p.organizationId());
		Integer last = jdbc.queryForObject("SELECT COALESCE(MAX(number), 0) FROM incident_reports WHERE organization_id = ?",
				Integer.class, p.organizationId());
		int number = (last == null ? 0 : last) + 1;
		UUID id = UUID.randomUUID();
		String name = anonymous ? null : userName(p.userId());
		boolean privacy = "PRIVACY".equals(r.type());
		boolean osha = "NEEDLESTICK".equals(r.type()) || "STAFF_INJURY".equals(r.type());
		jdbc.update("INSERT INTO incident_reports (id, organization_id, number, type, severity, title, description, occurred_at, "
				+ "discovered_on, location, people_involved, witnesses, immediate_actions, patient_id, anonymous, reported_by, reporter_name, "
				+ "hipaa_breach, osha_recordable) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
				id, p.organizationId(), number, r.type(), r.severity(), title, description, Timestamp.from(r.occurredAt()), discovered,
				clean(r.location(), 200), clean(r.peopleInvolved(), 4000), clean(r.witnesses(), 4000), clean(r.immediateActions(), 4000),
				r.patientId(), anonymous, anonymous ? null : p.userId(), name, privacy, osha);
		log(id, "CREATED", anonymous ? "Reported without a name." : "Reported by " + name + ".", anonymous ? null : p.userId(), name);
		// An anonymous reporter can't open the report again, so answer with what was saved and no link back
		if (anonymous) {
			return new Incident(id, number, r.type(), r.severity(), "NEW", title, description, r.occurredAt(), discovered, null, null,
					null, null, null, null, true, null, false, null, null, null, null, osha, privacy, null, null, null, Instant.now(),
					List.of(), List.of());
		}
		return get(p, id);
	}

	@Transactional
	public Incident review(UserPrincipal p, UUID id, ReviewRequest r) {
		RoleGuard.requireOrgAccess(p, PERM);
		Incident cur = get(p, id);
		if (r == null) {
			throw ApiException.badRequest("Nothing to change.");
		}
		String me = userName(p.userId());
		List<String> what = new ArrayList<>();
		if (r.type() != null && !r.type().equals(cur.type())) {
			if (!TYPES.contains(r.type())) {
				throw ApiException.badRequest("Choose what happened.");
			}
			set(id, "type", r.type());
			what.add("Type changed");
		}
		if (r.severity() != null && !r.severity().equals(cur.severity())) {
			if (!SEVERITIES.contains(r.severity())) {
				throw ApiException.badRequest("Choose how serious it was.");
			}
			set(id, "severity", r.severity());
			what.add("Severity changed to " + r.severity().toLowerCase());
		}
		if (r.assignedTo() != null && !r.assignedTo().equals(cur.assignedTo())) {
			Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE user_id = ? AND organization_id = ?", Integer.class,
					r.assignedTo(), p.organizationId());
			if (n == null || n == 0) {
				throw ApiException.badRequest("Assign it to someone in your practice.");
			}
			set(id, "assigned_to", r.assignedTo());
			what.add("Assigned to " + userName(r.assignedTo()));
		}
		if (r.rootCause() != null && !Objects.equals(clean(r.rootCause(), 8000), cur.rootCause())) {
			set(id, "root_cause", clean(r.rootCause(), 8000));
			what.add("Cause updated");
		}
		if (r.correctiveActions() != null && !Objects.equals(clean(r.correctiveActions(), 8000), cur.correctiveActions())) {
			set(id, "corrective_actions", clean(r.correctiveActions(), 8000));
			what.add("Actions taken updated");
		}
		if (r.oshaRecordable() != null && r.oshaRecordable() != cur.oshaRecordable()) {
			set(id, "osha_recordable", r.oshaRecordable());
			what.add(r.oshaRecordable() ? "Marked OSHA recordable" : "Marked not OSHA recordable");
		}
		if (r.hipaaBreach() != null && r.hipaaBreach() != cur.hipaaBreach()) {
			set(id, "hipaa_breach", r.hipaaBreach());
			what.add(r.hipaaBreach() ? "Marked as a possible HIPAA breach" : "Marked not a HIPAA breach");
		}
		if (r.peopleAffected() != null && !r.peopleAffected().equals(cur.peopleAffected())) {
			if (r.peopleAffected() < 0) {
				throw ApiException.badRequest("People affected can't be negative.");
			}
			set(id, "people_affected", r.peopleAffected());
			what.add("People affected: " + r.peopleAffected());
		}
		if (r.discoveredOn() != null && !r.discoveredOn().equals(cur.discoveredOn())) {
			set(id, "discovered_on", r.discoveredOn());
			what.add("Discovered date changed");
		}
		if (r.status() != null && !r.status().equals(cur.status())) {
			if (!STATUSES.contains(r.status())) {
				throw ApiException.badRequest("Choose a status.");
			}
			if ("CLOSED".equals(r.status())) {
				String actions = r.correctiveActions() != null ? clean(r.correctiveActions(), 8000) : cur.correctiveActions();
				if (actions == null) {
					throw ApiException.badRequest("Write what was done about it before closing the report.");
				}
				jdbc.update("UPDATE incident_reports SET status = 'CLOSED', closed_at = now(), closed_by_name = ? WHERE id = ?", me, id);
				what.add("Closed");
			} else {
				jdbc.update("UPDATE incident_reports SET status = ?, closed_at = NULL, closed_by_name = NULL WHERE id = ?", r.status(), id);
				what.add("CLOSED".equals(cur.status()) ? "Reopened" : "Status: " + label(r.status()));
			}
		}
		if (!what.isEmpty()) {
			jdbc.update("UPDATE incident_reports SET updated_at = now() WHERE id = ?", id);
			log(id, "REVIEW", String.join(" · ", what) + ".", p.userId(), me);
		}
		return get(p, id);
	}

	/** Reviewers and the (named) reporter can add information. */
	@Transactional
	public Incident comment(UserPrincipal p, UUID id, CommentRequest r) {
		get(p, id);
		String body = r == null ? null : clean(r.body(), 8000);
		if (body == null) {
			throw ApiException.badRequest("Write a note.");
		}
		log(id, "NOTE", body, p.userId(), userName(p.userId()));
		jdbc.update("UPDATE incident_reports SET updated_at = now() WHERE id = ?", id);
		return get(p, id);
	}

	/** Legal and regulatory deadlines that follow from the report. */
	static List<Deadline> deadlines(String type, boolean hipaaBreach, boolean osha, Integer affected, LocalDate discovered) {
		List<Deadline> out = new ArrayList<>();
		if (hipaaBreach) {
			out.add(new Deadline("Notify affected patients", discovered.plusDays(60),
					"HIPAA: without unreasonable delay and no later than 60 days after the breach was discovered."));
			if (affected != null && affected >= 500) {
				out.add(new Deadline("Notify HHS and local media", discovered.plusDays(60),
						"500 or more people affected: tell HHS and prominent media within 60 days of discovery."));
			} else {
				out.add(new Deadline("Report to HHS (yearly breach log)", LocalDate.of(discovered.getYear() + 1, 1, 1).plusDays(59),
						"Fewer than 500 people: report to HHS within 60 days after the end of the calendar year."));
			}
		}
		if (osha) {
			out.add(new Deadline("Record on the OSHA 300 log", discovered.plusDays(7),
					"Work injuries and illnesses must be recorded within 7 calendar days. A hospital stay, amputation or loss of an eye must be reported to OSHA within 24 hours; a death within 8 hours."));
			if ("NEEDLESTICK".equals(type)) {
				out.add(new Deadline("Record in the sharps injury log", discovered.plusDays(7),
						"OSHA bloodborne pathogens standard: log every sharps injury. Offer post-exposure evaluation right away."));
			}
		}
		return out;
	}

	private Incident shell(java.sql.ResultSet rs, UserPrincipal p) throws java.sql.SQLException {
		String reportedBy = rs.getString("reported_by");
		boolean anonymous = rs.getBoolean("anonymous");
		String type = rs.getString("type");
		boolean hipaa = rs.getBoolean("hipaa_breach");
		boolean osha = rs.getBoolean("osha_recordable");
		Integer affected = (Integer) rs.getObject("people_affected");
		LocalDate discovered = rs.getObject("discovered_on", LocalDate.class);
		String assigned = rs.getString("assigned_to");
		Timestamp closed = rs.getTimestamp("closed_at");
		String patient = rs.getString("patient_id");
		return new Incident(UUID.fromString(rs.getString("id")), rs.getInt("number"), type, rs.getString("severity"),
				rs.getString("status"), rs.getString("title"), rs.getString("description"), rs.getTimestamp("occurred_at").toInstant(),
				discovered, rs.getString("location"), rs.getString("people_involved"), rs.getString("witnesses"),
				rs.getString("immediate_actions"), patient == null ? null : UUID.fromString(patient), null, anonymous,
				anonymous ? null : rs.getString("reporter_name"), !anonymous && p.userId().toString().equals(reportedBy),
				assigned == null ? null : UUID.fromString(assigned), rs.getString("assigned_name"), rs.getString("root_cause"),
				rs.getString("corrective_actions"), osha, hipaa, affected, closed == null ? null : closed.toInstant(),
				rs.getString("closed_by_name"), rs.getTimestamp("created_at").toInstant(),
				deadlines(type, hipaa, osha, affected, discovered), List.of());
	}

	private void set(UUID id, String column, Object value) {
		jdbc.update("UPDATE incident_reports SET " + column + " = ? WHERE id = ?", value, id);
	}

	private void log(UUID incidentId, String kind, String body, UUID author, String authorName) {
		jdbc.update("INSERT INTO incident_updates (id, incident_id, kind, body, author_id, author_name) VALUES (?,?,?,?,?,?)",
				UUID.randomUUID(), incidentId, kind, body, author, authorName);
	}

	private String userName(UUID userId) {
		return jdbc.queryForList("SELECT full_name FROM users WHERE id = ?", String.class, userId).stream().findFirst().orElse("Someone");
	}

	private static String label(String status) {
		return Map.of("NEW", "New", "REVIEWING", "Reviewing", "CLOSED", "Closed").getOrDefault(status, status);
	}

	private static String clean(String v, int max) {
		if (v == null || v.isBlank()) {
			return null;
		}
		String s = v.strip();
		return s.length() > max ? s.substring(0, max) : s;
	}
}
