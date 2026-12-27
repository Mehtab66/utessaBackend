package com.crm.crm_backend.operations.application;

import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.FileCipher;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The yes and no questions every payer asks. Only the provider answers and confirms them, from their own login.
 * In the office only people with the "disclosures" permission can read them, and every time is written down.
 */
@Service
public class Disclosures {

	public static final String PERMISSION = "disclosures";
	/** Raise it when a question changes: everyone then has to confirm again. */
	static final int VERSION = 1;
	/** Payers want a recent signature. */
	private static final int RECENT_DAYS = 120;
	private static final int MAX_CLAIMS = 30;

	/** {@code explain} is the answer that needs an explanation. */
	public record Question(String key, String topic, String text, String explain) {
	}

	private static Question yes(String key, String topic, String text) {
		return new Question(key, topic, text, "YES");
	}

	static final List<Question> QUESTIONS = List.of(
			yes("license", "Licenses", "Has any license to practice ever been denied, limited, suspended, revoked or placed on probation, or did you give one up while an action was open?"),
			yes("licenseOpen", "Licenses", "Is any licensing board complaint, investigation or action open against you now?"),
			yes("dea", "Licenses", "Has your DEA or state controlled substance registration ever been denied, limited, suspended, revoked or given up?"),
			yes("board", "Licenses", "Has a certifying board ever denied, suspended or revoked your certification?"),
			yes("privileges", "Hospitals and training", "Have your hospital or facility privileges ever been denied, limited, suspended, revoked or not renewed, or did you resign to avoid an action?"),
			yes("training", "Hospitals and training", "Were you ever disciplined, suspended or asked to leave during school, internship, residency or fellowship?"),
			yes("employer", "Hospitals and training", "Has an employer or medical group ever ended your work because of your conduct or the quality of your care?"),
			yes("programs", "Insurance programs", "Have you ever been excluded, suspended, fined or sanctioned by Medicare, Medicaid or another government health program?"),
			yes("payers", "Insurance programs", "Has a health plan ever denied or ended your participation for a reason other than a full network?"),
			yes("claims", "Malpractice", "In the last 10 years, was any malpractice claim or lawsuit made against you, including open, settled and dismissed ones?"),
			yes("insurance", "Malpractice", "Has a malpractice insurer ever refused, cancelled, limited or not renewed your policy?"),
			yes("felony", "Legal", "Have you ever been convicted of, or pleaded guilty or no contest to, a felony?"),
			yes("misdemeanor", "Legal", "In the last 10 years, have you been convicted of, or pleaded guilty or no contest to, a misdemeanor other than a minor traffic offense?"),
			yes("charges", "Legal", "Are any criminal charges or government investigations open against you now?"),
			yes("military", "Legal", "Were you ever disciplined or discharged for conduct by a military service?"),
			yes("drugs", "Ability to practice", "Do you now use any illegal drugs, or use any drug in a way that is not prescribed?"),
			new Question("ability", "Ability to practice", "Can you do the essential work of your position safely, with or without reasonable accommodation?", "NO"));

	/** {@code answer} is YES or NO. {@code claims} belongs to the malpractice question only. */
	public record Answer(String answer, String details, List<Map<String, String>> claims) {
	}

	public record SaveRequest(Map<String, Answer> answers, String signedName, Boolean agree) {
	}

	public record View(UUID id, Instant viewedAt, String viewerName) {
	}

	public record Confirmed(UUID id, Instant confirmedAt, String signedName, boolean current) {
	}

	/** What the provider sees. {@code draft}: these answers are saved but not confirmed. */
	public record Own(List<Question> questions, Map<String, Answer> answers, boolean draft, Confirmed confirmed) {
	}

	public record Office(List<Question> questions, Map<String, Answer> answers, List<Confirmed> confirmed, List<View> views) {
	}

	/** For the list of what is done. It says nothing about the answers. */
	public record State(Instant confirmedAt, String signedName, boolean done, boolean draft, boolean old) {
	}

	private record Row(UUID id, UUID staffId, int version, byte[] answers, String signedName, Instant confirmedAt) {
	}

	private final JdbcTemplate jdbc;
	private final FileCipher cipher;
	private final ObjectMapper json;
	private final OpsSupport ops;

	public Disclosures(JdbcTemplate jdbc, FileCipher cipher, ObjectMapper json, OpsSupport ops) {
		this.jdbc = jdbc;
		this.cipher = cipher;
		this.json = json;
		this.ops = ops;
	}

	/** One line for every provider, or for one. */
	Map<UUID, State> states(UUID org, UUID staffId) {
		Map<UUID, State> out = new HashMap<>();
		jdbc.query("""
				SELECT staff_id, BOOL_OR(confirmed_at IS NULL) AS draft, MAX(confirmed_at) AS confirmed_at,
				  (ARRAY_AGG(question_version ORDER BY confirmed_at DESC NULLS LAST))[1] AS version,
				  (ARRAY_AGG(signed_name ORDER BY confirmed_at DESC NULLS LAST))[1] AS signed_name
				FROM ops_disclosures WHERE organization_id = ? AND (?::uuid IS NULL OR staff_id = ?) GROUP BY staff_id
				""", rs -> {
			Instant at = rs.getTimestamp("confirmed_at") == null ? null : rs.getTimestamp("confirmed_at").toInstant();
			out.put(rs.getObject("staff_id", UUID.class), new State(at, rs.getString("signed_name"), at != null && rs.getInt("version") == VERSION,
					rs.getBoolean("draft"), at != null && at.isBefore(Instant.now().minus(RECENT_DAYS, ChronoUnit.DAYS))));
		}, org, staffId, staffId);
		return out;
	}

	/* ── The provider ───────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public Own own(StaffMember m) {
		List<Row> rows = rows(m);
		Row draft = rows.stream().filter(r -> r.confirmedAt() == null).findFirst().orElse(null);
		Row last = rows.stream().filter(r -> r.confirmedAt() != null).findFirst().orElse(null);
		Row shown = draft != null ? draft : last;
		return new Own(QUESTIONS, shown == null ? Map.of() : read(shown.answers()), draft != null, last == null ? null : confirmed(last));
	}

	@Transactional
	public Own save(StaffMember m, SaveRequest r) {
		byte[] data = write(check(r, false));
		jdbc.update("""
				INSERT INTO ops_disclosures (id, organization_id, staff_id, question_version, answers) VALUES (?, ?, ?, ?, ?)
				ON CONFLICT (staff_id) WHERE confirmed_at IS NULL DO UPDATE SET answers = EXCLUDED.answers, question_version = EXCLUDED.question_version, updated_at = NOW()
				""", UUID.randomUUID(), m.getOrganizationId(), m.getId(), VERSION, data);
		return own(m);
	}

	@Transactional
	public Own confirm(UserPrincipal p, StaffMember m, SaveRequest r) {
		Map<String, Answer> answers = check(r, true);
		String name = OpsSupport.clean(r.signedName());
		if (name == null || name.length() > 200 || !Boolean.TRUE.equals(r.agree())) {
			throw ApiException.badRequest("Type your full name and tick the box to confirm.");
		}
		jdbc.update("DELETE FROM ops_disclosures WHERE staff_id = ? AND confirmed_at IS NULL", m.getId());
		jdbc.update("INSERT INTO ops_disclosures (id, organization_id, staff_id, question_version, answers, signed_name, confirmed_by, confirmed_at) VALUES (?, ?, ?, ?, ?, ?, ?, clock_timestamp())",
				UUID.randomUUID(), m.getOrganizationId(), m.getId(), VERSION, write(answers), name, p.userId());
		return own(m);
	}

	/* ── The office ─────────────────────────────────────────────────── */

	/** The answers the provider confirmed last. A draft is never shown. */
	@Transactional
	public Office office(UserPrincipal p, UUID staffId) {
		ops.require(p, OpsSupport.CREDS);
		ops.require(p, PERMISSION);
		StaffMember m = ops.staff(staffId);
		List<Row> rows = rows(m).stream().filter(r -> r.confirmedAt() != null).toList();
		if (rows.isEmpty()) {
			throw ApiException.notFound("The provider has not confirmed any answers yet.");
		}
		jdbc.update("INSERT INTO ops_disclosure_views (id, organization_id, staff_id, viewed_by, viewer_name) VALUES (?, ?, ?, ?, ?)",
				UUID.randomUUID(), ops.orgId(), staffId, p.userId(), ops.actorName(p));
		List<View> views = jdbc.query("SELECT id, viewed_at, viewer_name FROM ops_disclosure_views WHERE organization_id = ? AND staff_id = ? ORDER BY viewed_at DESC LIMIT 50",
				(rs, i) -> new View(rs.getObject("id", UUID.class), rs.getTimestamp("viewed_at").toInstant(), rs.getString("viewer_name")), ops.orgId(), staffId);
		return new Office(QUESTIONS, read(rows.get(0).answers()), rows.stream().map(Disclosures::confirmed).toList(), views);
	}

	/* ── helpers ────────────────────────────────────────────────────── */

	private List<Row> rows(StaffMember m) {
		return jdbc.query("SELECT * FROM ops_disclosures WHERE organization_id = ? AND staff_id = ? ORDER BY confirmed_at DESC NULLS FIRST",
				(rs, i) -> new Row(rs.getObject("id", UUID.class), rs.getObject("staff_id", UUID.class), rs.getInt("question_version"), rs.getBytes("answers"),
						rs.getString("signed_name"), rs.getTimestamp("confirmed_at") == null ? null : rs.getTimestamp("confirmed_at").toInstant()),
				m.getOrganizationId(), m.getId());
	}

	private static Confirmed confirmed(Row r) {
		return new Confirmed(r.id(), r.confirmedAt(), r.signedName(), r.version() == VERSION);
	}

	private static Map<String, Answer> check(SaveRequest r, boolean complete) {
		Map<String, Answer> out = new LinkedHashMap<>();
		Map<String, Answer> given = r == null || r.answers() == null ? Map.of() : r.answers();
		for (Question q : QUESTIONS) {
			Answer a = given.get(q.key());
			String answer = a == null ? null : a.answer();
			if (!"YES".equals(answer) && !"NO".equals(answer)) {
				if (complete) {
					throw ApiException.badRequest("Answer every question first. Missing: " + q.text());
				}
				continue;
			}
			boolean explain = q.explain().equals(answer);
			String details = explain ? OpsSupport.clean(a.details()) : null;
			if (details != null && details.length() > 4000) {
				throw ApiException.badRequest("An explanation is too long. Use 4,000 characters or less.");
			}
			List<Map<String, String>> claims = explain && "claims".equals(q.key()) ? claims(a.claims(), complete) : null;
			if (complete && explain && details == null && (claims == null || claims.isEmpty())) {
				throw ApiException.badRequest("Explain your answer to: " + q.text());
			}
			out.put(q.key(), new Answer(answer, details, claims));
		}
		return out;
	}

	private static List<Map<String, String>> claims(List<Map<String, String>> given, boolean complete) {
		List<Map<String, String>> out = new ArrayList<>();
		for (Map<String, String> c : given == null ? List.<Map<String, String>>of() : given) {
			Map<String, String> one = new LinkedHashMap<>();
			for (String f : List.of("happenedOn", "filedOn", "carrier", "status", "amount", "about")) {
				String v = OpsSupport.clean(c.get(f));
				if (v != null) {
					one.put(f, v.length() > 2000 ? v.substring(0, 2000) : v);
				}
			}
			if (one.isEmpty()) {
				continue;
			}
			if (complete && !(one.containsKey("happenedOn") && one.containsKey("status") && one.containsKey("about"))) {
				throw ApiException.badRequest("For each malpractice claim, enter when it happened, the status and what it was about.");
			}
			out.add(one);
		}
		if (out.size() > MAX_CLAIMS) {
			throw ApiException.badRequest("Add up to " + MAX_CLAIMS + " claims.");
		}
		return out;
	}

	private Map<String, Answer> read(byte[] stored) {
		try {
			return json.readValue(cipher.decrypt(stored), new TypeReference<LinkedHashMap<String, Answer>>() {
			});
		} catch (IOException ex) {
			throw new IllegalStateException("Stored answers can't be read", ex);
		}
	}

	private byte[] write(Map<String, Answer> answers) {
		try {
			return cipher.encrypt(json.writeValueAsBytes(answers));
		} catch (IOException ex) {
			throw new IllegalStateException(ex);
		}
	}
}
