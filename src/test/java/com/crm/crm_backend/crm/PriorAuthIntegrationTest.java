package com.crm.crm_backend.crm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import jakarta.servlet.http.Cookie;

/** Prior authorization in the sandbox, over HTTP. Availity is a small local server that answers like the samples in its API file. */
@AutoConfigureMockMvc
@TestPropertySource(properties = { "eligibility.mode=test", "availity.client-id=local-id", "availity.client-secret=local-secret", "eligibility.job-enabled=false",
		"ringcentral.sync-interval-ms=3600000" })
class PriorAuthIntegrationTest extends BillingIntegrationTestBase {

	private static final String R = "/api/v1/crm/referrals";
	private static final String ACCOUNT = "/api/v1/crm/insurance/account";

	private static final String QUESTIONS = """
			{"resourceType":"Bundle","type":"collection","entry":[
			 {"resource":{"resourceType":"Questionnaire","id":"q","item":[
			  {"linkId":"1","text":"What is the primary diagnosis?","type":"string","required":true},
			  {"linkId":"g","text":"Details","type":"group","item":[
			   {"linkId":"2","text":"Is this procedure medically necessary?","type":"boolean","required":true},
			   {"linkId":"3","text":"Select supporting documentation","type":"choice","answerOption":[{"valueString":"Imaging Results"},{"valueCoding":{"code":"N","display":"Physician Notes"}}]},
			   {"linkId":"4","text":"Kind of document","type":"choice","answerValueSet":"http://x.org/docs|1.0"},
			   {"linkId":"5","text":"Only a note","type":"display"},
			   {"linkId":"6","text":"Since when?","type":"date"}]}]}},
			 {"resource":{"resourceType":"ValueSet","id":"docs","url":"http://x.org/docs","compose":{"include":[{"concept":[{"code":"LAB","display":"Lab Reports"}]}]}}},
			 {"resource":{"resourceType":"QuestionnaireResponse","item":[{"linkId":"1","answer":[{"valueString":"Osteoarthritis (M17.11)"}]}]}}]}""";

	private static final HttpServer server = start();
	private static final List<String> asked = new CopyOnWriteArrayList<>();
	private static volatile String need;
	private static volatile String services = "{}";
	private static volatile String submit;
	private static volatile String inquire;
	private static volatile int code;

	@MockitoBean
	JavaMailSender mail;
	@Autowired
	MockMvc mvc;
	@Autowired
	ObjectMapper json;
	@Autowired
	JdbcTemplate jdbc;

	UUID org;
	Cookie user;

	private static HttpServer start() {
		try {
			HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			s.createContext("/", x -> {
				String path = x.getRequestURI().toString();
				String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
				String out;
				int status = 200;
				if (path.equals("/token")) {
					out = "{\"access_token\":\"t\",\"expires_in\":300}";
				} else {
					asked.add(x.getRequestMethod() + " " + path + " " + x.getRequestHeaders().getFirst("availity-payer-id") + " " + body);
					status = code;
					out = path.endsWith("cds-services") ? services : path.endsWith("order-sign") ? need : path.endsWith("$questionnaire-package") ? QUESTIONS : path.endsWith("$submit") ? submit : inquire;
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

	@DynamicPropertySource
	static void urls(DynamicPropertyRegistry r) {
		String base = "http://127.0.0.1:" + server.getAddress().getPort();
		// Even when Utessa's own address is wrong, prior authorization goes only to the sandbox
		r.add("availity.base-url", () -> base + "/wrong");
		r.add("availity.live-base-url", () -> base + "/live");
		r.add("availity.sandbox-base-url", () -> base + "/sandbox");
		r.add("availity.token-url", () -> base + "/token");
	}

	@AfterAll
	static void stop() {
		server.stop(0);
	}

	@BeforeEach
	void setUp() {
		asked.clear();
		code = 200;
		need = needs("covered", "auth-needed");
		submit = decision("queued", "A4", "AUTH-PENDED-5001");
		inquire = decision("complete", "A1", "AUTH-OK-1");
		org = practice(2).getId();
		user = memberSession(org, "OWNER");
	}

	@Test
	void aPendedRequestIsApprovedLaterAndNothingRealIsSent() throws Exception {
		String url = referral();
		JsonNode before = ok(get(url.replace("prior-auth/", "")), null);
		JsonNode first = ok(get(url), null);
		assertThat(first.path("available").asBoolean()).isTrue();
		assertThat(first.path("stories")).hasSize(3);

		JsonNode t = ok(post(url), "{\"story\":\"KNEE\"}").at("/tests/0");
		assertThat(t.path("status").asText()).isEqualTo("NEEDED");
		assertThat(t.path("message").asText()).isEqualTo("From the insurer.");
		String one = url + "/" + t.path("id").asText();
		refused(409, post(one + "/status"), null); // not sent yet
		refused(409, post(one + "/submit"), "{\"answers\":{}}");

		JsonNode q = ok(post(one + "/questions"), null).at("/tests/0/questions");
		assertThat(q.findValuesAsText("id")).containsExactly("1", "2", "3", "4", "6");
		assertThat(q.findValuesAsText("type")).containsExactly("TEXT", "YES_NO", "CHOICE", "CHOICE", "DATE");
		assertThat(q.at("/0/value").asText()).isEqualTo("Osteoarthritis (M17.11)");
		assertThat(q.at("/2/options").toString()).isEqualTo("[\"Imaging Results\",\"Physician Notes\"]");
		assertThat(q.at("/3/options").toString()).isEqualTo("[\"Lab Reports\"]");

		refused(400, post(one + "/submit"), "{\"answers\":{\"1\":\"Knee\"}}"); // a required answer is missing
		refused(400, post(one + "/submit"), "{\"answers\":{\"1\":\"Knee\",\"2\":\"Maybe\"}}");
		refused(400, post(one + "/submit"), "{\"answers\":{\"1\":\"Knee\",\"2\":\"Yes\",\"6\":\"soon\"}}");
		JsonNode sent = ok(post(one + "/submit"), "{\"answers\":{\"1\":\"Private words\",\"2\":\"Yes\",\"3\":\"Physician Notes\",\"6\":\"2026-01-02\"}}").at("/tests/0");
		assertThat(sent.path("status").asText()).isEqualTo("PENDING");
		assertThat(sent.path("number").asText()).isEqualTo("AUTH-PENDED-5001");
		assertThat(sent.at("/answers/1").asText()).isEqualTo("Private words");
		refused(409, post(one + "/submit"), "{\"answers\":{\"1\":\"x\",\"2\":\"Yes\"}}"); // sent once only

		JsonNode done = ok(post(one + "/status"), null).at("/tests/0");
		assertThat(done.path("status").asText()).isEqualTo("APPROVED");
		assertThat(done.path("number").asText()).isEqualTo("AUTH-OK-1");

		assertThat(asked).hasSize(4).allMatch(a -> a.startsWith("POST /sandbox/api/v1/prior-auth/fhir/r4/") && a.contains(" AVLTY001 "));
		assertThat(asked).noneMatch(a -> a.contains("Realname") || a.contains("W-REAL") || a.contains("Private words"));
		assertThat(asked.get(0)).contains("cds-services/order-sign").contains("MBR5001").contains("27447");
		assertThat(asked.get(2)).contains("Claim/$submit").contains("PriorAuthSubmissionRequest");
		assertThat(asked.get(3)).contains("Claim/$inquire").contains("AUTH-PENDED-5001");
		assertThat(jdbc.queryForObject("SELECT answers_enc FROM crm_prior_auth_tests WHERE organization_id = ?", String.class, org)).doesNotContain("Private words");
		// The referral's own authorization is untouched
		JsonNode after = ok(get(url.replace("prior-auth/", "")), null);
		for (String f : List.of("status", "authorizationStatus", "authorizationNumber")) {
			assertThat(after.findPath(f)).isEqualTo(before.findPath(f));
		}
	}

	@Test
	void everyAnswerGetsTheRightWord() throws Exception {
		String url = referral();
		for (String[] c : new String[][] { { "covered", "no-auth", "NOT_NEEDED" }, { "covered", "satisfied", "NOT_NEEDED" }, { "not-covered", "no-auth", "NOT_COVERED" },
				{ "covered", "conditional", "UNCLEAR" }, { "", "", "UNCLEAR" } }) {
			need = needs(c[0], c[1]);
			assertThat(ok(post(url), "{\"story\":\"VISIT\"}").at("/tests/0/status").asText()).as(c[0] + " " + c[1]).isEqualTo(c[2]);
		}
		need = needs("covered", "auth-needed");
		for (String[] c : new String[][] { { "A1", "APPROVED" }, { "A2", "PARTIAL" }, { "A6", "PARTIAL" }, { "A3", "DENIED" }, { "CT", "UNCLEAR" }, { "NA", "NOT_NEEDED" } }) {
			submit = decision("complete", c[0], "N-1");
			assertThat(ok(post(ready(url)), "{\"answers\":{\"1\":\"x\",\"2\":\"No\"}}").at("/tests/0/status").asText()).as(c[0]).isEqualTo(c[1]);
		}
	}

	@Test
	void problemsAreExplainedAndTheStepStaysOpen() throws Exception {
		String url = referral();
		String submitUrl = ready(url);
		code = 400;
		submit = "{\"resourceType\":\"OperationOutcome\",\"issue\":[{\"diagnostics\":\"missing Claim\"}]}";
		assertThat(refused(502, post(submitUrl), "{\"answers\":{\"1\":\"x\",\"2\":\"Yes\"}}")).contains("missing Claim");
		code = 200;
		assertThat(refused(502, post(submitUrl), "{\"answers\":{\"1\":\"x\",\"2\":\"Yes\"}}")).contains("missing Claim");
		assertThat(ok(get(url), null).at("/tests/0/status").asText()).isEqualTo("QUESTIONS");
		code = 403;
		assertThat(refused(502, post(url), "{\"story\":\"MRI\"}")).contains("not be allowed");
		code = 404;
		assertThat(refused(502, post(url), "{\"story\":\"MRI\"}")).contains("does not offer");
		code = 200;
		refused(400, post(url), "{\"story\":\"OTHER\"}");
	}

	@Test
	void aLiveAccountAndOtherPracticesCannotUseIt() throws Exception {
		String url = referral();
		String submitUrl = ready(url);
		asked.clear();
		ok(put(ACCOUNT), "{\"mode\":\"LIVE\",\"clientId\":\"i\",\"clientSecret\":\"s\",\"monthlyLimit\":5,\"agreed\":true}");
		assertThat(ok(get(url), null).path("available").asBoolean()).isFalse();
		refused(409, post(url), "{\"story\":\"MRI\"}");
		refused(409, post(submitUrl), "{\"answers\":{\"1\":\"x\",\"2\":\"Yes\"}}");
		assertThat(asked).isEmpty();

		org = practice(1).getId();
		user = memberSession(org, "OWNER");
		refused(404, get(url), null);
		refused(404, post(url), "{\"story\":\"MRI\"}");
		refused(404, post(submitUrl), "{\"answers\":{\"1\":\"x\",\"2\":\"Yes\"}}");
	}

	@Test
	void theAccessCheckSendsOnlyTheInsurerWithLiveKeys() throws Exception {
		String url = ACCOUNT + "/prior-auth-access";
		String aetna = "{\"payerId\":\"60054\"}";
		refused(409, post(url), aetna); // no live keys of their own
		ok(put(ACCOUNT), "{\"mode\":\"TEST\",\"clientId\":\"i\",\"clientSecret\":\"s\",\"monthlyLimit\":5,\"agreed\":false}");
		refused(409, post(url), aetna);
		ok(put(ACCOUNT), "{\"mode\":\"LIVE\",\"clientId\":\"i2\",\"clientSecret\":\"s2\",\"monthlyLimit\":5,\"agreed\":true}");
		assertThat(asked).isEmpty();

		services = "{\"services\":[{\"hook\":\"order-sign\"}]}";
		assertThat(ok(post(url), aetna).path("result").asText()).isEqualTo("AVAILABLE");
		assertThat(asked).containsExactly("GET /live/api/v1/prior-auth/fhir/r4/cds-services 60054 ");
		services = "{\"services\":[]}";
		assertThat(ok(post(url), aetna).path("result").asText()).isEqualTo("UNCLEAR");
		code = 403;
		assertThat(ok(post(url), aetna).path("result").asText()).isEqualTo("NO_PERMISSION");
		services = "<html>Cloudflare</html>";
		assertThat(ok(post(url), aetna).path("result").asText()).isEqualTo("BLOCKED");
		code = 401;
		assertThat(ok(post(url), aetna).path("result").asText()).isEqualTo("KEYS");
		code = 404;
		assertThat(ok(post(url), aetna).path("detail").asText()).contains("404");
		refused(400, post(url), "{\"payerId\":\"\"}");
		refused(400, post(url), "{\"payerId\":\"a\\r\\nb\"}");

		int before = asked.size();
		user = memberSession(org, "FRONT");
		refused(403, post(url), aetna);
		assertThat(asked).hasSize(before);
	}

	// ── helpers ─────────────────────────────────────────────────────────

	private static String needs(String covered, String auth) {
		return "{\"cards\":[{\"summary\":\"s\",\"detail\":\"From the insurer.\"}],\"systemActions\":[{\"type\":\"update\",\"resource\":{\"extension\":[{\"url\":"
				+ "\"http://hl7.org/fhir/us/davinci-crd/StructureDefinition/ext-coverage-information\",\"extension\":[{\"url\":\"covered\",\"valueCode\":\"" + covered
				+ "\"},{\"url\":\"pa-needed\",\"valueCode\":\"" + auth + "\"}]}]}}]}";
	}

	private static String decision(String outcome, String action, String number) {
		String base = "http://hl7.org/fhir/us/davinci-pas/StructureDefinition/";
		return "{\"resourceType\":\"Bundle\",\"entry\":[{\"resource\":{\"resourceType\":\"ClaimResponse\",\"outcome\":\"" + outcome + "\",\"extension\":[{\"url\":\"" + base
				+ "extension-administrationReferenceNumber\",\"valueString\":\"" + number + "\"}],\"item\":[{\"adjudication\":[{\"extension\":[{\"url\":\"" + base
				+ "extension-reviewAction\",\"extension\":[{\"url\":\"" + base + "extension-reviewActionCode\",\"valueCodeableConcept\":{\"coding\":[{\"code\":\"" + action
				+ "\"}]}}]}]}]}]}}]}";
	}

	/** A test with the questions open. Returns its submit address. */
	private String ready(String url) throws Exception {
		String one = url + "/" + ok(post(url), "{\"story\":\"MRI\"}").at("/tests/0/id").asText();
		ok(post(one + "/questions"), null);
		return one + "/submit";
	}

	private String referral() throws Exception {
		JsonNode r = ok(post(R), "{\"direction\":\"INBOUND\",\"patientFirstName\":\"Realname\",\"patientLastName\":\"Poe\",\"patientPhone\":\"5125551234\","
				+ "\"patientDateOfBirth\":\"1980-02-03\",\"serviceRequested\":\"Cardiology\",\"insurancePayer\":\"Aetna\",\"memberId\":\"W-REAL\"}");
		return "/api/v1/crm/prior-auth/referrals/" + r.path("id").asText();
	}

	private MockHttpServletResponse call(MockHttpServletRequestBuilder req, String body) throws Exception {
		if (body != null) {
			req.contentType(MediaType.APPLICATION_JSON).content(body);
		}
		return mvc.perform(req.cookie(user)).andReturn().getResponse();
	}

	private JsonNode ok(MockHttpServletRequestBuilder req, String body) throws Exception {
		MockHttpServletResponse res = call(req, body);
		assertThat(res.getStatus()).as(res.getContentAsString()).isBetween(200, 299);
		return json.readTree(res.getContentAsString());
	}

	private String refused(int status, MockHttpServletRequestBuilder req, String body) throws Exception {
		MockHttpServletResponse res = call(req, body);
		assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(status);
		return res.getContentAsString();
	}
}
