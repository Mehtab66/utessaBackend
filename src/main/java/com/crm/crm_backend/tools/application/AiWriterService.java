package com.crm.crm_backend.tools.application;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * AI Writer: drafts letters and messages a healthcare practice writes every day. It can fill in details
 * from a patient, a provider and a referral partner the person is allowed to open. It never invents
 * clinical facts: anything it doesn't know is left as a [placeholder] for the person to fill in.
 */
@Service
public class AiWriterService {

	/** What can be written, with the guidance the AI gets for each. */
	static final Map<String, String[]> KINDS = Map.ofEntries(
			Map.entry("REFERRAL_LETTER", new String[] { "Referral letter",
					"A referral letter from the provider to a specialist or another practice: reason for referral, relevant history, what is being asked, urgency, and how to reach the practice." }),
			Map.entry("PRIOR_AUTH", new String[] { "Prior authorization / medical necessity letter",
					"A letter of medical necessity to an insurance company asking to approve a service, test, drug or device: patient and member details, requested service with codes, clinical reasons, what was tried before, and a clear request." }),
			Map.entry("APPEAL", new String[] { "Insurance denial appeal",
					"A formal appeal of a denied insurance claim or authorization: claim details, the denial reason, why the service was medically necessary or correctly billed, supporting documents enclosed, and the request to reverse the decision." }),
			Map.entry("PATIENT_LETTER", new String[] { "Letter to a patient",
					"A letter to a patient in plain, warm language at about a 6th-grade reading level. Short sentences. Clear next steps and how to contact the practice." }),
			Map.entry("PATIENT_MESSAGE", new String[] { "Text or portal message to a patient",
					"A short message to a patient for text (SMS) or the patient portal: under 320 characters, friendly, no medical details beyond what's needed, and how to reach the practice." }),
			Map.entry("STAFF_MEMO", new String[] { "Memo to staff",
					"An internal memo or announcement to practice staff: what is changing, why, when, and what each person needs to do." }),
			Map.entry("POLICY", new String[] { "Policy or procedure",
					"A practice policy or standard operating procedure with these parts: Purpose, Scope, Policy, Procedure (numbered steps), Responsibilities, Related regulations (for example HIPAA or OSHA) where relevant, and Review date." }),
			Map.entry("JOB_POSTING", new String[] { "Job posting",
					"A job posting for a healthcare practice: summary, responsibilities, required and preferred qualifications (licenses and certifications), schedule, benefits placeholder, and how to apply." }),
			Map.entry("EMAIL", new String[] { "Professional email",
					"A clear, professional email." }),
			Map.entry("OTHER", new String[] { "Other",
					"Whatever the person asks for." }));

	static final Map<String, String> REVISIONS = Map.of(
			"SHORTER", "Make it about half as long. Keep every fact, date, code and next step.",
			"SIMPLER", "Rewrite it in plain language at about a 6th-grade reading level, with short sentences. Keep every fact.",
			"FORMAL", "Make the tone more formal and professional.",
			"WARMER", "Make the tone warmer and more caring, still professional.",
			"FIX", "Fix grammar, spelling and unclear sentences only. Change nothing else.");

	public record DraftRequest(String kind, String instructions, String tone, UUID patientId, UUID providerId, UUID partnerId) {
	}

	public record ReviseRequest(String text, String how, String language, String instructions) {
	}

	public record Draft(UUID id, String kind, String kindLabel, String title, String instructions, String body, Instant createdAt) {
	}

	public record Revised(String body) {
	}

	private static final String SYSTEM = """
			You are the writing assistant of a US healthcare practice. You write documents staff will review, \
			edit and send. Write in clear, simple English unless asked for another language.
			Rules:
			- Never invent clinical facts, diagnoses, codes, dates, results, names, phone numbers or policy numbers. \
			When something needed is not given, put a short placeholder in square brackets, like [diagnosis and ICD-10 code] \
			or [date of service].
			- Use only the details given in the request and the record details below.
			- Plain text only: no Markdown, no asterisks, no # headings. Use blank lines between paragraphs; \
			simple numbered or dashed lists are fine.
			- For letters, include the date, a greeting, the body, and a sign-off with [Name], [Title] placeholders \
			when the sender is not given.
			- Answer with the document only. No notes to the user before or after it.""";

	private final AiClient ai;
	private final JdbcTemplate jdbc;

	public AiWriterService(AiClient ai, JdbcTemplate jdbc) {
		this.ai = ai;
		this.jdbc = jdbc;
	}

	@Transactional
	public Draft draft(UserPrincipal p, DraftRequest r, String tz) {
		if (r == null || r.kind() == null || !KINDS.containsKey(r.kind())) {
			throw ApiException.badRequest("Choose what to write.");
		}
		String what = r.instructions() == null ? "" : r.instructions().strip();
		if (what.isEmpty() && "OTHER".equals(r.kind())) {
			throw ApiException.badRequest("Say what you want written.");
		}
		if (what.length() > 6000) {
			throw ApiException.badRequest("The instructions are too long (6,000 characters at most).");
		}
		String[] kind = KINDS.get(r.kind());
		StringBuilder ctx = new StringBuilder();
		String practice = jdbc.queryForList("SELECT name FROM organizations WHERE id = ?", String.class, p.organizationId())
				.stream().findFirst().orElse("the practice");
		ctx.append("Practice: ").append(practice).append('\n');
		ctx.append("Today's date: ").append(LocalDate.now(zone(tz)).format(DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US))).append('\n');
		String subject = null;
		if (r.patientId() != null) {
			RoleGuard.requireOrgAccess(p, "patients");
			Map<String, Object> pt = one("SELECT full_name, first_name, last_name, date_of_birth, phone, email, street, city, state, zip, "
					+ "insurance_payer, insurance_plan, insurance_member_id, insurance_group, policy_holder, reason_for_visit, preferred_language, mrn "
					+ "FROM crm_patients WHERE id = ? AND organization_id = ?", r.patientId(), p.organizationId(), "This patient isn't in your practice.");
			subject = str(pt.get("full_name"));
			ctx.append("\nPatient:\n");
			field(ctx, "Name", pt.get("full_name"));
			field(ctx, "Date of birth", pt.get("date_of_birth"));
			field(ctx, "MRN", pt.get("mrn"));
			field(ctx, "Phone", pt.get("phone"));
			field(ctx, "Address", join(", ", str(pt.get("street")), str(pt.get("city")), join(" ", str(pt.get("state")), str(pt.get("zip")))));
			field(ctx, "Insurance", join(" · ", str(pt.get("insurance_payer")), str(pt.get("insurance_plan"))));
			field(ctx, "Member ID", pt.get("insurance_member_id"));
			field(ctx, "Group number", pt.get("insurance_group"));
			field(ctx, "Policy holder", pt.get("policy_holder"));
			field(ctx, "Reason for visit", pt.get("reason_for_visit"));
			field(ctx, "Preferred language", pt.get("preferred_language"));
		}
		if (r.providerId() != null) {
			RoleGuard.requireAny(p, "creds", "staff");
			Map<String, Object> pr = one("SELECT first_name, last_name, job_title, designation, specialty, npi, license_type, license_number, "
					+ "email, work_phone, phone FROM staff_members WHERE id = ? AND organization_id = ?", r.providerId(), p.organizationId(),
					"This provider isn't in your practice.");
			ctx.append("\nSending provider (the letter is from them):\n");
			field(ctx, "Name", join(" ", join(" ", str(pr.get("first_name")), str(pr.get("last_name"))), str(pr.get("designation"))));
			field(ctx, "Title", pr.get("job_title"));
			field(ctx, "Specialty", pr.get("specialty"));
			field(ctx, "NPI", pr.get("npi"));
			field(ctx, "License", join(" ", str(pr.get("license_type")), str(pr.get("license_number"))));
			field(ctx, "Phone", pr.get("work_phone") != null ? pr.get("work_phone") : pr.get("phone"));
			field(ctx, "Email", pr.get("email"));
		}
		if (r.partnerId() != null) {
			RoleGuard.requireOrgAccess(p, "referrals");
			Map<String, Object> rp = one("SELECT name, specialty, contact_name, phone, fax, email, street, city, state, zip, npi "
					+ "FROM crm_referral_partners WHERE id = ? AND organization_id = ?", r.partnerId(), p.organizationId(),
					"This referral partner isn't in your practice.");
			ctx.append("\nRecipient (the letter goes to them):\n");
			field(ctx, "Name", rp.get("name"));
			field(ctx, "Specialty", rp.get("specialty"));
			field(ctx, "Contact person", rp.get("contact_name"));
			field(ctx, "Phone", rp.get("phone"));
			field(ctx, "Fax", rp.get("fax"));
			field(ctx, "Address", join(", ", str(rp.get("street")), str(rp.get("city")), join(" ", str(rp.get("state")), str(rp.get("zip")))));
			field(ctx, "NPI", rp.get("npi"));
		}
		String tone = r.tone() == null || r.tone().isBlank() ? "professional" : r.tone().strip().toLowerCase(Locale.ROOT);
		String prompt = "Write this: " + kind[0] + ".\n" + kind[1] + "\nTone: " + tone + ".\n\n"
				+ "Details from the person asking:\n" + (what.isEmpty() ? "(none: write a ready-to-fill template)" : what)
				+ "\n\nRecord details:\n" + ctx;
		String body = ai.ask(p.organizationId(), SYSTEM, prompt, null, 4000);
		String title = kind[0] + (subject != null ? " · " + subject : "");
		UUID id = UUID.randomUUID();
		jdbc.update("INSERT INTO ai_drafts (id, organization_id, user_id, kind, title, instructions, body) VALUES (?,?,?,?,?,?,?)",
				id, p.organizationId(), p.userId(), r.kind(), cut(title, 200), what.isEmpty() ? null : what, body);
		// Keep each person's 30 newest drafts
		jdbc.update("DELETE FROM ai_drafts WHERE user_id = ? AND id NOT IN (SELECT id FROM ai_drafts WHERE user_id = ? ORDER BY created_at DESC LIMIT 30)",
				p.userId(), p.userId());
		return new Draft(id, r.kind(), kind[0], title, what.isEmpty() ? null : what, body, Instant.now());
	}

	public Revised revise(UserPrincipal p, ReviseRequest r) {
		if (r == null || r.text() == null || r.text().isBlank()) {
			throw ApiException.badRequest("There's no text to change.");
		}
		if (r.text().length() > 20000) {
			throw ApiException.badRequest("The text is too long (20,000 characters at most).");
		}
		String how;
		if ("TRANSLATE".equals(r.how())) {
			String lang = r.language() == null ? "" : r.language().strip();
			if (lang.isEmpty() || lang.length() > 40) {
				throw ApiException.badRequest("Choose a language.");
			}
			how = "Translate it into " + lang + ". Keep names, dates, numbers, codes and [placeholders] as they are. "
					+ "Use plain, everyday words a patient would understand.";
		} else if ("CUSTOM".equals(r.how())) {
			String ins = r.instructions() == null ? "" : r.instructions().strip();
			if (ins.isEmpty() || ins.length() > 2000) {
				throw ApiException.badRequest("Say how to change it.");
			}
			how = ins;
		} else if (r.how() != null && REVISIONS.containsKey(r.how())) {
			how = REVISIONS.get(r.how());
		} else {
			throw ApiException.badRequest("Choose how to change it.");
		}
		String body = ai.ask(p.organizationId(), SYSTEM, "Change the document below. " + how + "\nAnswer with the changed document only.\n\n" + r.text(), null, 4000);
		return new Revised(body);
	}

	@Transactional(readOnly = true)
	public List<Draft> drafts(UserPrincipal p) {
		return jdbc.query("SELECT * FROM ai_drafts WHERE user_id = ? AND organization_id = ? ORDER BY created_at DESC LIMIT 30",
				(rs, i) -> {
					String k = rs.getString("kind");
					return new Draft(UUID.fromString(rs.getString("id")), k, KINDS.containsKey(k) ? KINDS.get(k)[0] : k,
							rs.getString("title"), rs.getString("instructions"), rs.getString("body"), rs.getTimestamp("created_at").toInstant());
				}, p.userId(), p.organizationId());
	}

	@Transactional
	public void deleteDraft(UserPrincipal p, UUID id) {
		if (jdbc.update("DELETE FROM ai_drafts WHERE id = ? AND user_id = ?", id, p.userId()) == 0) {
			throw ApiException.notFound("Draft not found.");
		}
	}

	private Map<String, Object> one(String sql, UUID id, UUID org, String missing) {
		List<Map<String, Object>> rows = jdbc.queryForList(sql, id, org);
		if (rows.isEmpty()) {
			throw ApiException.notFound(missing);
		}
		return rows.get(0);
	}

	private static void field(StringBuilder b, String label, Object v) {
		String s = str(v);
		if (s != null) {
			b.append("- ").append(label).append(": ").append(s).append('\n');
		}
	}

	private static String str(Object v) {
		if (v == null) {
			return null;
		}
		String s = v.toString().strip();
		return s.isEmpty() ? null : s;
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

	private static String cut(String v, int max) {
		return v.length() > max ? v.substring(0, max) : v;
	}

	static ZoneId zone(String tz) {
		try {
			return tz == null || tz.isBlank() ? ZoneId.of("America/New_York") : ZoneId.of(tz);
		} catch (Exception ex) {
			return ZoneId.of("America/New_York");
		}
	}
}
