package com.crm.crm_backend.crm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.crm.application.AvailityClient;
import com.crm.crm_backend.crm.application.EligibilityChecks;
import com.crm.crm_backend.crm.application.EligibilityClient.Answer;
import com.crm.crm_backend.crm.application.EligibilityClient.Person;
import com.crm.crm_backend.crm.application.EligibilityClient.Question;
import com.crm.crm_backend.crm.application.EligibilityConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import jakarta.servlet.http.Cookie;

/** Insurance checks and authorizations over HTTP. The clearinghouse is a small local server; the real one is never called. */
@AutoConfigureMockMvc
@TestPropertySource(properties = { "eligibility.mode=live", "availity.client-id=local-id", "availity.client-secret=local&secret", "availity.poll-ms=20", "availity.patience-seconds=1", "eligibility.job-enabled=false",
		"eligibility.monthly-limit=4", "ringcentral.sync-interval-ms=3600000" })
class InsuranceIntegrationTest extends BillingIntegrationTestBase {

	private static final String R = "/api/v1/crm/referrals";
	private static final String I = "/api/v1/crm/insurance";
	private static final String NPI = "1999999984";

	private static final String ACTIVE = """
			{"id":"77","status":"Complete","statusCode":"4","plans":[{"status":"Inactive","statusCode":"6","planName":"Old plan"},
			 {"status":"Active Coverage","statusCode":"1","planName":"Gold PPO","eligibilityStartDate":"2024-01-01T00:00:00.000+0000","benefits":[
			  {"name":"Hospital","type":"48","amounts":{"coPayment":{"inNetwork":[{"amount":"2000","units":"Dollars"}]}}},
			  {"name":"Office Visit","type":"98","amounts":{"coPayment":{"inNetwork":[{"amount":"40","units":"Dollars","amountTimePeriod":"Visit","authorizationRequired":true}],
			    "outOfNetwork":[{"amount":"90","units":"Dollars"}]},"coInsurance":{"inNetwork":[{"amount":"0.2","units":"Percent"}]}}},
			  {"name":"Health Benefit Plan Coverage","type":"30","amounts":{"deductibles":{"inNetwork":[{"total":"1000","totalTimePeriod":"Calendar Year","remaining":"500","level":"Individual"}]}}}]}]}""";
	private static final String INACTIVE = """
			{"id":"78","statusCode":"4","plans":[{"status":"Inactive","statusCode":"6"}]}""";
	private static final String WAITING = """
			{"id":"77","status":"In Progress","statusCode":"0"}""";
	private static final String INSURERS = """
			{"totalCount":4,"count":4,"configurations":[
			 {"payerId":"AETNA","payerName":"AETNA","elements":{"providerNpi":{"allowed":true,"required":true},"patientGender":{"allowed":true,"required":false}}},
			 {"payerId":"AETBH","payerName":"AETNA BETTER HEALTH","elements":{"providerTaxId":{"allowed":true,"required":true},"providerLastName":{"allowed":true,"required":true,"maxLength":5},
			  "asOfDate":{"allowed":false}}},
			 {"payerId":"CIGNA","payerName":"CIGNA","elements":{}},{"payerId":"MCDTX","payerName":"MEDICAID TX","elements":{}}]}""";

	private static final HttpServer server = start();
	private static final List<String> asked = new CopyOnWriteArrayList<>();
	private static final List<String> signIns = new CopyOnWriteArrayList<>();
	private static volatile String reply;
	private static volatile int code;
	/** How often the insurer is still working on it before the answer is there. */
	private static volatile int waiting;
	private static volatile int tokenCode = 200;
	private static volatile boolean tokenEnded;

	@MockitoBean
	JavaMailSender mail;
	@Autowired
	MockMvc mvc;
	@Autowired
	ObjectMapper json;
	@Autowired
	JdbcTemplate jdbc;
	@Autowired
	EligibilityChecks checks;

	UUID org;
	Cookie owner;

	private static HttpServer start() {
		try {
			HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			s.createContext("/", x -> {
				String path = x.getRequestURI().toString();
				String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
				int status = 200;
				String out;
				if (path.equals("/oauth/v1/token")) {
					signIns.add(body);
					status = tokenCode;
					out = "{\"access_token\":\"T" + signIns.size() + "\",\"expires_in\":300}";
				} else if (path.startsWith("/configurations")) {
					out = INSURERS;
				} else if (tokenEnded) {
					tokenEnded = false;
					status = 401;
					out = "{}";
				} else if (x.getRequestMethod().equals("DELETE")) {
					asked.add("DELETE " + path);
					x.sendResponseHeaders(204, -1);
					x.close();
					return;
				} else {
					asked.add(x.getRequestMethod() + " " + path + " " + body + " " + x.getRequestHeaders().getFirst("X-Api-Mock-Scenario-ID"));
					out = waiting > 0 ? WAITING : reply;
					status = waiting > 0 ? 202 : code;
					waiting--;
				}
				byte[] bytes = out.getBytes(StandardCharsets.UTF_8);
				x.sendResponseHeaders(status, bytes.length);
				x.getResponseBody().write(bytes);
				x.close();
			});
			s.start();
			return s;
		} catch (IOException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static String url(String path) {
		return "http://127.0.0.1:" + server.getAddress().getPort() + path;
	}

	@DynamicPropertySource
	static void urls(DynamicPropertyRegistry r) {
		r.add("availity.base-url", () -> url(""));
		r.add("availity.token-url", () -> url("/oauth/v1/token"));
	}

	@AfterAll
	static void stop() {
		server.stop(0);
	}

	@BeforeEach
	void setUp() {
		jdbc.update("DELETE FROM crm_eligibility_checks WHERE status <> 'DONE'");
		asked.clear();
		answer(200, ACTIVE);
		waiting = 0;
		org = practice(1).getId();
		owner = memberSession(org, "OWNER");
	}

	// ── the check ───────────────────────────────────────────────────────

	@Test
	void staffCheckShowsPlanCopayAndDeductibleAndKeepsTheStep() throws Exception {
		npi(false, false);
		Ref r = incoming("Ann", "W1");
		step(r, "accept", "{}");
		assertThat(asked).isEmpty(); // nothing by itself until the practice turns it on
		refused(400, post(checksOf(r)), "{\"rank\":\"PRIMARY\"}"); // the insurer was not chosen from the list
		insure(r, "PRIMARY", "Aetna", "AETNA", "W1");

		JsonNode queued = ok(post(checksOf(r)), "{\"rank\":\"PRIMARY\",\"referralId\":\"" + r.id() + "\"}");
		assertThat(queued.at("/checks/0/status").asText()).isEqualTo("QUEUED");
		waiting = 2; // the insurer needs a moment
		tokenEnded = true; // and Availity ended our sign-in early
		checks.drain();
		assertThat(signIns.get(0)).contains("grant_type=client_credentials").contains("client_id=local-id").contains("client_secret=local%26secret").contains("scope=auth_extend_m2m");
		// Sent once and looked at twice more; never deleted there (each request is billed)
		assertThat(asked).hasSize(3);
		assertThat(asked.get(0)).startsWith("POST /api/v1/coverages ").contains("\"payerIdentifier\":\"AETNA\"").contains("\"providerNpi\":\"" + NPI + "\"")
				.contains("\"memberIdentifier\":\"W1\"").contains("\"patientFirstName\":\"Ann\"").contains("\"patientLastName\":\"Poe\"")
				.contains("\"patientBirthDate\":\"1980-02-03\"").contains("\"subscriberRelationshipCode\":\"18\"").contains("\"serviceTypes\":[\"30\"]")
				.contains("\"asOfDate\":\"" + LocalDate.now() + "\"").doesNotContain("patientGender").endsWith(" null");
		assertThat(asked.get(1)).startsWith("GET /api/v1/coverages/77");
		assertThat(asked).noneMatch(a -> a.startsWith("DELETE"));

		JsonNode c = info(r).at("/checks/0");
		assertThat(c.path("outcome").asText()).isEqualTo("ACTIVE");
		assertThat(c.path("current").asBoolean()).isTrue();
		JsonNode s = c.path("summary");
		assertThat(s.path("plan").asText()).isEqualTo("Gold PPO");
		assertThat(s.path("starts").asText()).isEqualTo("2024-01-01");
		// Office visit in the network, not the hospital and not out of network
		assertThat(s.path("copay")).hasSize(1);
		assertThat(s.at("/copay/0/amount").asText()).isEqualTo("$40");
		assertThat(s.at("/coinsurance/0/amount").asText()).isEqualTo("20%");
		assertThat(s.at("/deductible/0/period").asText()).isEqualTo("Calendar Year");
		assertThat(s.at("/deductible/1/amount").asText()).isEqualTo("$500");
		assertThat(s.at("/deductible/1/period").asText()).isEqualTo("Remaining");
		assertThat(s.at("/authorization/0").asText()).contains("Office");
		// Benefits are stored encrypted
		assertThat(jdbc.queryForObject("SELECT summary_enc FROM crm_eligibility_checks WHERE patient_id = ?", String.class, r.patient())).doesNotContain("Gold PPO");

		JsonNode ref = referral(r);
		assertThat(ref.path("status").asText()).isEqualTo("INSURANCE_VERIFICATION");
		assertThat(ref.path("insuranceStatus").asText()).isEqualTo("ACTIVE");
		assertThat(ref.path("nextStep").asText()).isEqualTo("Coverage is active: record the authorization");
		assertThat(jdbc.queryForObject("SELECT insurance_verified FROM crm_patients WHERE id = ?", Boolean.class, r.patient())).isTrue();
		assertThat(tasks(r)).noneMatch(t -> t.contains("insurance"));
		assertThat(jdbc.queryForList("SELECT detail FROM crm_access_log WHERE patient_id = ?", String.class, r.patient())).contains("Asked the insurer about the coverage");

		// Another insurance: the old answer does not count for it
		insure(r, "PRIMARY", "Cigna", "CIGNA", "X9");
		assertThat(info(r).at("/checks/0/current").asBoolean()).isFalse();
		assertThat(referral(r).path("insuranceStatus").isNull()).isTrue();
		assertThat(jdbc.queryForObject("SELECT insurance_verified FROM crm_patients WHERE id = ?", Boolean.class, r.patient())).isFalse();
	}

	@Test
	void notActiveOrRefusedMakesATaskAndNeverDeclines() throws Exception {
		npi(false, false);
		Ref r = incoming("Bob", "W2");
		step(r, "accept", "{}");
		insure(r, "PRIMARY", "Aetna", "AETNA", "W2");
		answer(200, INACTIVE);
		check(r);
		JsonNode ref = referral(r);
		assertThat(ref.path("status").asText()).isEqualTo("INSURANCE_VERIFICATION");
		assertThat(ref.path("insuranceStatus").asText()).isEqualTo("INACTIVE");
		assertThat(ref.path("nextStep").asText()).startsWith("Coverage problem");
		assertThat(tasks(r)).anyMatch(t -> t.contains("is not active"));

		answer(200, "{\"id\":\"1\",\"statusCode\":\"19\",\"validationMessages\":[{\"field\":\"memberId\",\"code\":\"72\",\"errorMessage\":\"Invalid\"}]}");
		check(r);
		JsonNode c = info(r).at("/checks/0");
		assertThat(c.path("outcome").asText()).isEqualTo("UNCONFIRMED");
		assertThat(c.path("errorText").asText()).contains("member ID is not right");
		assertThat(referral(r).path("insuranceStatus").asText()).isEqualTo("INACTIVE"); // an unclear answer changes nothing
		assertThat(tasks(r)).anyMatch(t -> t.contains("could not confirm"));
	}

	@Test
	void aBusyInsurerIsAskedAgainLater() throws Exception {
		npi(false, false);
		Ref r = incoming("Cat", "W3");
		insure(r, "PRIMARY", "Aetna", "AETNA", "W3");
		answer(200, "{\"id\":\"1\",\"statusCode\":\"7\",\"status\":\"Communication Error\"}");
		check(r);
		JsonNode c = info(r).at("/checks/0");
		assertThat(c.path("status").asText()).isEqualTo("QUEUED");
		assertThat(c.path("errorText").asText()).contains("tries again in a minute");
		checks.drain();
		assertThat(posts()).hasSize(1); // its turn has not come
		answer(200, ACTIVE);
		check(r); // the button asks right now and does not start a second one
		assertThat(info(r).path("checks")).hasSize(1);
		assertThat(info(r).at("/checks/0/outcome").asText()).isEqualTo("ACTIVE");
	}

	@Test
	void aRefusedKeyAndAnEmptyAnswerAreExplained() throws Exception {
		npi(false, false);
		Ref r = incoming("Kay", "W4");
		insure(r, "PRIMARY", "Aetna", "AETNA", "W4");
		answer(403, "{\"message\":\"Forbidden\"}");
		check(r);
		assertThat(info(r).at("/checks/0/errorText").asText()).contains("Utessa support");
		answer(200, "{\"id\":\"1\",\"statusCode\":\"4\",\"plans\":[]}");
		check(r);
		assertThat(info(r).at("/checks/0/outcome").asText()).isEqualTo("UNCONFIRMED");
	}

	@Test
	void monthlyLimitStopsMoreChecks() throws Exception {
		npi(false, false);
		Ref r = incoming("Lim", "W5");
		insure(r, "PRIMARY", "Aetna", "AETNA", "W5");
		for (int n = 0; n < 4; n++) {
			check(r);
		}
		refused(409, post(checksOf(r)), "{\"rank\":\"PRIMARY\"}");
		assertThat(info(r).path("problem").asText()).contains("4 insurance checks");
		assertThat(posts()).hasSize(4);
		assertThat(ok(get(I + "/settings"), null).path("usedThisMonth").asInt()).isEqualTo(4);
	}

	// ── by itself ───────────────────────────────────────────────────────

	@Test
	void acceptAndTwoDaysBeforeTheVisitWhenThePracticeTurnedItOn() throws Exception {
		npi(true, true);
		Ref r = incoming("Dan", "W6");
		insure(r, "PRIMARY", "Aetna", "AETNA", "W6");
		step(r, "accept", "{}");
		checks.drain();
		assertThat(reasons(r)).containsExactly("ACCEPTED");
		step(r, "insurance", "{\"insuranceStatus\":\"ACTIVE\",\"authorizationStatus\":\"NOT_NEEDED\"}");
		step(r, "schedule", "{\"appointmentAt\":\"" + Instant.now().plus(30, ChronoUnit.HOURS) + "\"}");
		checks.beforeVisits();
		assertThat(reasons(r)).containsExactly("ACCEPTED"); // checked just now, no need to pay again
		jdbc.update("UPDATE crm_eligibility_checks SET created_at = NOW() - INTERVAL '5 days' WHERE patient_id = ?", r.patient());
		checks.beforeVisits();
		checks.beforeVisits();
		checks.drain();
		checks.beforeVisits();
		assertThat(reasons(r)).containsExactly("ACCEPTED", "BEFORE_VISIT");
		// A bad answer before the visit leaves the appointment alone
		assertThat(referral(r).path("status").asText()).isEqualTo("SCHEDULED");
	}

	@Test
	void missingDetailsMakeATaskInsteadOfACheck() throws Exception {
		npi(true, false);
		Ref r = incoming("Eve", "W7");
		step(r, "accept", "{}"); // "Aetna" was typed, not chosen from the list
		checks.drain();
		assertThat(asked).isEmpty();
		assertThat(info(r).at("/checks/0/errorText").asText()).contains("insurance company from the list");
		assertThat(tasks(r)).anyMatch(t -> t.contains("something is missing"));
	}

	// ── insurance on file ───────────────────────────────────────────────

	@Test
	void insuranceOfAParentAndASecondInsurance() throws Exception {
		npi(false, false);
		Ref r = incoming("Fay", "W8");
		refused(400, put(I + "/patients/" + r.patient() + "/PRIMARY"), "{\"payerName\":\"Aetna\",\"memberId\":\"A*1\"}");
		ok(put(I + "/patients/" + r.patient() + "/PRIMARY"), "{\"payerName\":\"Aetna\",\"payerId\":\"AETNA\",\"memberId\":\"W8\",\"holder\":\"PARENT\"}");
		ok(put(I + "/patients/" + r.patient() + "/PRIMARY"), "{\"payerName\":\"Aetna\",\"payerId\":\"AETNA\",\"memberId\":\"W8\",\"holder\":\"PARENT\","
				+ "\"holderFirstName\":\"Max\",\"holderLastName\":\"Poe\",\"holderBirthDate\":\"1950-04-05\"}");
		assertThat(jdbc.queryForObject("SELECT policy_holder FROM crm_patients WHERE id = ?", String.class, r.patient())).isEqualTo("Parent");
		check(r);
		assertThat(asked.get(0)).contains("\"patientFirstName\":\"Fay\"").contains("\"subscriberRelationshipCode\":\"19\"").doesNotContain("Max");

		insure(r, "SECONDARY", "Medicaid TX", "MCDTX", "S1");
		answer(200, INACTIVE);
		ok(post(checksOf(r)), "{\"rank\":\"SECONDARY\"}");
		checks.drain();
		// The second insurance says nothing about the first
		assertThat(jdbc.queryForObject("SELECT insurance_verified FROM crm_patients WHERE id = ?", Boolean.class, r.patient())).isTrue();
		assertThat(ok(delete(I + "/patients/" + r.patient() + "/SECONDARY"), null).path("secondary").isNull()).isTrue();

		// The next patient with the same insurer does not need the list again
		Ref next = incoming("Gil", "W9");
		assertThat(info(next).at("/primary/payerId").asText()).isEqualTo("AETNA");
	}

	@Test
	void onlyTheRightPeopleSeeAndChangeInsurance() throws Exception {
		npi(false, false);
		Ref r = incoming("Hal", "W10");
		insure(r, "PRIMARY", "Aetna", "AETNA", "W10");
		Cookie mine = owner;
		UUID here = org;
		org = practice(1).getId();
		owner = memberSession(org, "OWNER");
		refused(404, get(I + "/patients/" + r.patient()), null);
		refused(404, post(checksOf(r)), "{\"rank\":\"PRIMARY\"}");
		refused(404, put(I + "/patients/" + r.patient() + "/PRIMARY"), "{\"payerName\":\"X\"}");
		owner = mine;
		org = here;
		refused(400, put(I + "/settings"), "{\"npi\":\"1999999985\",\"onAccept\":false,\"beforeVisit\":false}");
		refused(400, put(I + "/settings"), "{\"npi\":\"\",\"onAccept\":true,\"beforeVisit\":false}");
		owner = memberSession(org, "BILLING");
		MockHttpServletResponse res = call(put(I + "/settings"), "{\"npi\":\"" + NPI + "\",\"onAccept\":false,\"beforeVisit\":false}");
		assertThat(res.getStatus()).isEqualTo(403);
	}

	@Test
	void anInsurerGetsExactlyTheFieldsItAsksFor() throws Exception {
		JsonNode found = ok(get(I + "/payers").param("q", "aetna"), null);
		assertThat(found).hasSize(2);
		assertThat(found.at("/0/id").asText()).isEqualTo("AETNA");

		npi(false, false);
		Ref r = incoming("Jon", "W12");
		insure(r, "PRIMARY", "Aetna Better Health", "AETBH", "W12");
		check(r);
		assertThat(asked).isEmpty(); // nothing leaves before everything is there
		assertThat(info(r).at("/checks/0/errorText").asText()).contains("practice tax ID");
		refused(400, put(I + "/settings"), "{\"npi\":\"" + NPI + "\",\"taxId\":\"12\",\"onAccept\":false,\"beforeVisit\":false}");
		ok(put(I + "/settings"), "{\"npi\":\"" + NPI + "\",\"taxId\":\"12-3456789\",\"onAccept\":false,\"beforeVisit\":false}");
		check(r);
		// The insurer's rules use the older names (providerTaxId); the check uses Availity Extend's (providerTaxIdentifier)
		assertThat(asked.get(0)).contains("\"providerTaxIdentifier\":\"123456789\"").doesNotContain("asOfDate").containsPattern("\"providerLastName\":\"[^\"]{1,5}\"");
	}

	@Test
	void anInsurerThatTakesTooLongIsAskedAgainLater() throws Exception {
		npi(false, false);
		Ref r = incoming("Lea", "W13");
		insure(r, "PRIMARY", "Aetna", "AETNA", "W13");
		waiting = 10000;
		check(r);
		assertThat(info(r).at("/checks/0/status").asText()).isEqualTo("QUEUED");
		assertThat(info(r).at("/checks/0/errorText").asText()).contains("has not answered yet");
		assertThat(posts()).hasSize(1);
		waiting = 0;
	}

	@Test
	void testModeNeverSendsARealPatient() {
		AvailityClient test = client("test", "secret");
		Question real = new Question("AETNA", NPI, null, "Real Clinic", "REAL99", null, new Person("Jane", "Real", LocalDate.of(1975, 5, 5), "F", "TX"), "18", null);
		assertThat(test.check(real).outcome()).isEqualTo("ACTIVE");
		assertThat(asked.get(0)).doesNotContain("Real").doesNotContain("REAL99").doesNotContain("1975").contains("\"memberIdentifier\":\"MBR1001\"").endsWith(" null");
		asked.clear();
		// Each sandbox insurer gets its own made-up member, so ended and not-found answers can be tried too
		Question ended = new Question("BPHP01", NPI, null, "Real Clinic", "REAL99", null, real.patient(), "18", null);
		test.check(ended);
		assertThat(asked.get(0)).contains("\"payerIdentifier\":\"BPHP01\"").contains("\"memberIdentifier\":\"MBR1002\"").contains("\"patientLastName\":\"Johnson\"")
				.doesNotContain("Real").doesNotContain("REAL99");
		assertThat(test.payers("sandbox")).extracting(com.crm.crm_backend.crm.application.EligibilityClient.Payer::id).containsExactly("EGCH01", "BPHP01", "SCB001", "NSBP01");
		asked.clear();
		assertThat(client("live", "").check(real).code()).isEqualTo("OFF");
		tokenCode = 401;
		Answer a = client("live", "wrong").check(real);
		tokenCode = 200;
		assertThat(a.code()).isEqualTo("KEY");
		assertThat(asked).isEmpty();
	}

	private static AvailityClient client(String mode, String secret) {
		return new AvailityClient(new EligibilityConfig(mode, "id", secret, "auth_extend_m2m", 10), url(""), url("/oauth/v1/token"), 20, 1);
	}

	// ── authorization ───────────────────────────────────────────────────

	@Test
	void authorizationDatesVisitsAndWarnings() throws Exception {
		Ref r = incoming("Ida", "W11");
		step(r, "accept", "{}");
		LocalDate today = LocalDate.now();
		step(r, "insurance", "{\"insuranceStatus\":\"ACTIVE\",\"authorizationStatus\":\"REQUESTED\",\"authorization\":{\"requestedOn\":\"" + today.minusDays(2) + "\"}}");
		JsonNode ref = referral(r);
		assertThat(ref.path("status").asText()).isEqualTo("AUTHORIZATION_PENDING");
		assertThat(ref.path("dueOn").asText()).isEqualTo(today.plusDays(5).toString()); // 7 days after it was requested

		step(r, "authorization", "{\"authorizationStatus\":\"DENIED\"}");
		ref = referral(r);
		assertThat(ref.path("status").asText()).isEqualTo("AUTHORIZATION_PENDING");
		assertThat(ref.path("attention").asBoolean()).isTrue();
		assertThat(ref.path("nextStep").asText()).startsWith("Authorization denied");

		refused(400, post(R + "/" + r.id() + "/steps/authorization"), "{\"authorizationStatus\":\"APPROVED\",\"authorization\":{\"startsOn\":\"" + today
				+ "\",\"expiresOn\":\"" + today.minusDays(1) + "\"}}");
		refused(400, post(R + "/" + r.id() + "/steps/authorization"), "{\"authorizationStatus\":\"APPROVED\",\"authorization\":{\"visits\":0}}");
		step(r, "authorization", "{\"authorizationStatus\":\"APPROVED\",\"authorizationNumber\":\"A77\",\"authorization\":{\"startsOn\":\"" + today
				+ "\",\"expiresOn\":\"" + today.plusDays(2) + "\",\"visits\":1}}");
		ref = referral(r);
		assertThat(ref.path("status").asText()).isEqualTo("CONTACTING_PATIENT");
		assertThat(ref.path("authorizationNumber").asText()).isEqualTo("A77");
		assertThat(ref.path("authorizationProblem").isNull()).isTrue();

		step(r, "schedule", "{\"appointmentAt\":\"" + Instant.now().plus(5, ChronoUnit.DAYS) + "\"}");
		ref = referral(r);
		assertThat(ref.path("authorizationProblem").asText()).isEqualTo("Authorization ends before the visit");
		assertThat(ref.path("attention").asBoolean()).isTrue();
		step(r, "authorization", "{\"authorizationStatus\":\"APPROVED\",\"authorizationNumber\":\"A77\",\"authorization\":{\"expiresOn\":\"" + today.plusDays(60)
				+ "\",\"visits\":1}}");
		assertThat(referral(r).path("authorizationProblem").isNull()).isTrue();
		step(r, "seen", "{}");
		assertThat(referral(r).path("authorizationVisitsUsed").asInt()).isEqualTo(1);
	}

	// ── helpers ─────────────────────────────────────────────────────────

	record Ref(UUID id, UUID patient) {
	}

	private static List<String> posts() {
		return asked.stream().filter(a -> a.startsWith("POST")).toList();
	}

	private static void answer(int status, String body) {
		code = status;
		reply = body;
	}

	private void npi(boolean onAccept, boolean beforeVisit) throws Exception {
		ok(put(I + "/settings"), "{\"npi\":\"" + NPI + "\",\"onAccept\":" + onAccept + ",\"beforeVisit\":" + beforeVisit + "}");
	}

	private Ref incoming(String first, String member) throws Exception {
		JsonNode r = ok(post(R), "{\"direction\":\"INBOUND\",\"patientFirstName\":\"" + first + "\",\"patientLastName\":\"Poe\",\"patientPhone\":\"512555"
				+ (1000 + (int) (Math.random() * 8999)) + "\",\"patientDateOfBirth\":\"1980-02-03\",\"serviceRequested\":\"Cardiology\",\"insurancePayer\":\"Aetna\",\"memberId\":\""
				+ member + "\"}");
		return new Ref(UUID.fromString(r.path("id").asText()), UUID.fromString(r.path("patientId").asText()));
	}

	private void insure(Ref r, String rank, String name, String payerId, String member) throws Exception {
		ok(put(I + "/patients/" + r.patient() + "/" + rank), "{\"payerName\":\"" + name + "\",\"payerId\":\"" + payerId + "\",\"memberId\":\"" + member
				+ "\",\"referralId\":\"" + r.id() + "\"}");
	}

	private String checksOf(Ref r) {
		return I + "/patients/" + r.patient() + "/checks";
	}

	private void check(Ref r) throws Exception {
		ok(post(checksOf(r)), "{\"rank\":\"PRIMARY\",\"referralId\":\"" + r.id() + "\"}");
		checks.drain();
	}

	private JsonNode info(Ref r) throws Exception {
		return ok(get(I + "/patients/" + r.patient()).param("referralId", r.id().toString()), null);
	}

	private JsonNode referral(Ref r) throws Exception {
		return ok(get(R + "/" + r.id()), null);
	}

	private void step(Ref r, String step, String body) throws Exception {
		ok(post(R + "/" + r.id() + "/steps/" + step), body);
	}

	private List<String> tasks(Ref r) {
		return jdbc.queryForList("SELECT title FROM crm_tasks WHERE patient_id = ? AND status::text NOT IN ('COMPLETED', 'DONE', 'CANCELLED')", String.class, r.patient());
	}

	private List<String> reasons(Ref r) {
		return jdbc.queryForList("SELECT reason FROM crm_eligibility_checks WHERE patient_id = ? ORDER BY created_at", String.class, r.patient());
	}

	private MockHttpServletResponse call(MockHttpServletRequestBuilder req, String body) throws Exception {
		if (body != null) {
			req.contentType(MediaType.APPLICATION_JSON).content(body);
		}
		return mvc.perform(req.cookie(owner)).andReturn().getResponse();
	}

	private JsonNode ok(MockHttpServletRequestBuilder req, String body) throws Exception {
		MockHttpServletResponse res = call(req, body);
		assertThat(res.getStatus()).as(res.getContentAsString()).isBetween(200, 299);
		return res.getContentAsString().isEmpty() ? null : json.readTree(res.getContentAsString());
	}

	private void refused(int status, MockHttpServletRequestBuilder req, String body) throws Exception {
		MockHttpServletResponse res = call(req, body);
		assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(status);
	}
}
