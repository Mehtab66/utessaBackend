package com.crm.crm_backend.crm.application;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.crm.crm_backend.crm.api.dto.PriorAuthDtos.Access;
import com.crm.crm_backend.crm.api.dto.PriorAuthDtos.Info;
import com.crm.crm_backend.crm.api.dto.PriorAuthDtos.Story;
import com.crm.crm_backend.crm.api.dto.PriorAuthDtos.Test;
import com.crm.crm_backend.crm.application.EligibilityClient.Account;
import com.crm.crm_backend.crm.application.PriorAuthAnswers.Ask;
import com.crm.crm_backend.crm.application.PriorAuthAnswers.Result;
import com.crm.crm_backend.crm.infrastructure.ReferralRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Prior authorization through Availity, sandbox only (live keys can only ask which services an insurer offers). Every request is one of the ready bodies from Availity's own sandbox collection
 * (resources/availity/prior-auth), so nothing about a real patient and nothing staff typed ever leaves Utessa. The referral itself is
 * never changed. Requests run outside a transaction: Availity may be slow.
 */
@Service
public class PriorAuthService {

	/** Availity's test insurer. */
	private static final String PAYER = "AVLTY001";
	private static final List<Story> STORIES = List.of(
			new Story("MRI", "MRI of the lower back", "72148", "Michael Torres"),
			new Story("KNEE", "Total knee replacement", "27447", "Kyle Chen"),
			new Story("VISIT", "Office visit", "99214", "Ethan Brooks"));
	private static final int MAX_ANSWER = 2000;

	private final JdbcTemplate jdbc;
	private final CrmSupport support;
	private final ReferralRepository referrals;
	private final AvailityAccounts accounts;
	private final AvailityClient client;
	private final TokenCipher cipher;
	private final ObjectMapper json = new ObjectMapper();

	public PriorAuthService(JdbcTemplate jdbc, CrmSupport support, ReferralRepository referrals, AvailityAccounts accounts, AvailityClient client, TokenCipher cipher) {
		this.jdbc = jdbc;
		this.support = support;
		this.referrals = referrals;
		this.accounts = accounts;
		this.client = client;
		this.cipher = cipher;
	}

	public Info info(UserPrincipal who, UUID referralId) {
		check(who, referralId);
		return new Info(accounts.sandbox(support.orgId()) != null, STORIES,
				jdbc.query("SELECT * FROM crm_prior_auth_tests WHERE organization_id = ? AND referral_id = ? ORDER BY created_at DESC LIMIT 10", (rs, i) -> test(rs),
						support.orgId(), referralId));
	}

	/** Step 1: is an authorization needed? */
	public Info start(UserPrincipal who, UUID referralId, String story) {
		check(who, referralId);
		if (STORIES.stream().noneMatch(s -> s.key().equals(story))) {
			throw ApiException.badRequest("Choose a test order.");
		}
		Result r = PriorAuthAnswers.need(ask(story, "need", "cds-services/order-sign"));
		jdbc.update("INSERT INTO crm_prior_auth_tests (id, organization_id, referral_id, story, status, message, requested_by_name) VALUES (?, ?, ?, ?, ?, ?, ?)",
				UUID.randomUUID(), support.orgId(), referralId, story, r.status(), CrmSupport.truncate(r.message(), 1000), support.actorName(who));
		return info(who, referralId);
	}

	/** Step 2: what does the insurer want to know? */
	public Info questions(UserPrincipal who, UUID referralId, UUID id) {
		Test t = require(who, referralId, id, Set.of("NEEDED"));
		List<Ask> asks = PriorAuthAnswers.questions(ask(t.story(), "questions", "Questionnaire/$questionnaire-package"));
		if (asks.isEmpty()) {
			throw new ApiException(HttpStatus.BAD_GATEWAY, "Availity sent no questions. Try again in a minute.");
		}
		change("status = 'QUESTIONS', questions = ?", id, "NEEDED", write(asks));
		return info(who, referralId);
	}

	/** Step 3: send the request. The sandbox's ready request goes out; the answers stay in Utessa. */
	public Info submit(UserPrincipal who, UUID referralId, UUID id, Map<String, String> answers) {
		Test t = require(who, referralId, id, Set.of("QUESTIONS"));
		String kept = write(valid(t.questions(), answers));
		Result r = decision(ask(t.story(), "submit", "Claim/$submit"));
		change("status = ?, message = ?, auth_number = ?, answers_enc = ?, submitted_at = NOW()", id, "QUESTIONS", r.status(),
				CrmSupport.truncate(r.message(), 1000), CrmSupport.truncate(r.number(), 100), cipher.encrypt(kept));
		return info(who, referralId);
	}

	/** Step 4: did the insurer decide? */
	public Info status(UserPrincipal who, UUID referralId, UUID id) {
		Test t = require(who, referralId, id, Set.of("PENDING", "APPROVED", "PARTIAL", "UNCLEAR"));
		if (t.submittedAt() == null) {
			throw ApiException.conflict("This request was not sent yet.");
		}
		Result r = decision(ask(t.story(), "status", "Claim/$inquire"));
		change("status = ?, message = ?, auth_number = COALESCE(?, auth_number)", id, t.status(), r.status(), CrmSupport.truncate(r.message(), 1000),
				CrmSupport.truncate(r.number(), 100));
		return info(who, referralId);
	}

	/** May the practice's live keys use prior authorization with this insurer? Asks only for its list of services, nothing about a patient. */
	public Access access(UserPrincipal who, String payerId) {
		support.requireAdmin(who);
		Account a = accounts.of(support.orgId());
		if (!a.own() || !a.live()) {
			throw ApiException.conflict("Connect your live Availity keys first.");
		}
		AvailityClient.Reply r = client.priorAuthServices(a, payerId);
		return switch (r.status()) {
			case 0 -> new Access("BLOCKED", null);
			case 401 -> new Access("KEYS", null);
			case 403 -> new Access("NO_PERMISSION", null);
			default -> {
				if (r.status() == 200 && r.body() != null && !r.body().path("services").isEmpty()) {
					yield new Access("AVAILABLE", null);
				}
				String why = PriorAuthAnswers.problem(r.body());
				yield new Access("UNCLEAR", r.status() == 200 ? "Availity listed no services." : "Availity answered with code " + r.status() + "."
						+ (why == null ? "" : " It says: " + CrmSupport.truncate(why, 300)));
			}
		};
	}

	// ── helpers ─────────────────────────────────────────────────────────

	private void check(UserPrincipal who, UUID referralId) {
		InsuranceService.requireAccess(who);
		referrals.findByIdAndOrganizationId(referralId, support.orgId()).orElseThrow(() -> ApiException.notFound("Referral not found."));
	}

	private Test require(UserPrincipal who, UUID referralId, UUID id, Set<String> statuses) {
		check(who, referralId);
		Test t = jdbc.query("SELECT * FROM crm_prior_auth_tests WHERE id = ? AND organization_id = ? AND referral_id = ?", (rs, i) -> test(rs), id, support.orgId(),
				referralId).stream().findFirst().orElseThrow(() -> ApiException.notFound("Test not found."));
		if (!statuses.contains(t.status())) {
			throw ApiException.conflict("This step is already done. Please reload the page.");
		}
		return t;
	}

	/** Two people on the same step: the second answer is dropped. */
	private void change(String set, UUID id, String from, Object... values) {
		Object[] all = new Object[values.length + 2];
		System.arraycopy(values, 0, all, 0, values.length);
		all[values.length] = id;
		all[values.length + 1] = from;
		jdbc.update("UPDATE crm_prior_auth_tests SET " + set + ", updated_at = NOW() WHERE id = ? AND status = ?", all);
	}

	private JsonNode ask(String story, String step, String path) {
		Account a = accounts.sandbox(support.orgId());
		if (a == null) {
			throw ApiException.conflict("Prior authorization works only with Availity's sandbox for now. Connect your sandbox keys on the Integrations page.");
		}
		AvailityClient.Reply r = client.priorAuth(a, PAYER, path, ready(story, step));
		if (r.status() == 404) {
			throw new ApiException(HttpStatus.BAD_GATEWAY, "Availity's sandbox does not offer this step (404).");
		}
		if (r.status() >= 300 || r.body() == null) {
			String why = PriorAuthAnswers.problem(r.body());
			throw new ApiException(HttpStatus.BAD_GATEWAY, "Availity could not answer (" + r.status() + ")." + (why == null ? " Try again in a minute."
					: " It says: " + CrmSupport.truncate(why, 300)));
		}
		return r.body();
	}

	private static Result decision(JsonNode answer) {
		Result r = PriorAuthAnswers.decision(answer);
		if (r == null) {
			String why = PriorAuthAnswers.problem(answer);
			throw new ApiException(HttpStatus.BAD_GATEWAY, "Availity sent no decision." + (why == null ? " Try again in a minute." : " It says: " + CrmSupport.truncate(why, 300)));
		}
		return r;
	}

	private static String ready(String story, String step) {
		String folder = switch (story) {
			case "MRI" -> "mri";
			case "KNEE" -> "knee";
			default -> "visit";
		};
		try (InputStream in = new ClassPathResource("availity/prior-auth/" + folder + "/" + step + ".json").getInputStream()) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static Map<String, String> valid(List<Ask> asks, Map<String, String> answers) {
		Map<String, String> out = new LinkedHashMap<>();
		for (Ask q : asks) {
			String v = CrmSupport.clean(answers.get(q.id()));
			if (v == null) {
				if (q.required()) {
					throw ApiException.badRequest("Please answer: " + q.text());
				}
				continue;
			}
			boolean fits = v.length() <= MAX_ANSWER && switch (q.type()) {
				case "YES_NO" -> Set.of("Yes", "No").contains(v);
				case "CHOICE" -> q.options().contains(v);
				case "NUMBER" -> v.matches("-?\\d{1,15}(\\.\\d{1,6})?");
				case "DATE" -> day(v);
				default -> true;
			};
			if (!fits) {
				throw ApiException.badRequest("Please check the answer to: " + q.text());
			}
			out.put(q.id(), v);
		}
		return out;
	}

	private static boolean day(String v) {
		try {
			LocalDate.parse(v);
			return true;
		} catch (DateTimeParseException ex) {
			return false;
		}
	}

	private Test test(ResultSet rs) throws SQLException {
		String answers = rs.getString("answers_enc");
		String plain = answers == null ? null : cipher.decrypt(answers);
		return new Test(rs.getObject("id", UUID.class), rs.getString("story"), rs.getString("status"), rs.getString("message"),
				read(rs.getString("questions"), new TypeReference<List<Ask>>() {
				}, List.of()), read(plain, new TypeReference<Map<String, String>>() {
				}, Map.of()), rs.getString("auth_number"), rs.getTimestamp("submitted_at") == null ? null : rs.getTimestamp("submitted_at").toInstant(),
				rs.getString("requested_by_name"), rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());
	}

	private <T> T read(String text, TypeReference<T> type, T none) {
		try {
			return text == null ? none : json.readValue(text, type);
		} catch (JsonProcessingException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private String write(Object value) {
		try {
			return json.writeValueAsString(value);
		} catch (JsonProcessingException ex) {
			throw new IllegalStateException(ex);
		}
	}
}
