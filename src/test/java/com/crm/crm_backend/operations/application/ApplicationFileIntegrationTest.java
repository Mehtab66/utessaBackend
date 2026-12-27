package com.crm.crm_backend.operations.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.operations.domain.EmploymentStatus;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.shared.security.FileCipher;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.servlet.http.Cookie;

/** Groups, locations, the provider's application file and the private disclosure answers. */
@AutoConfigureMockMvc
@TestPropertySource(properties = "app.file-encryption-key=test-only-file-encryption-key-0123456789")
class ApplicationFileIntegrationTest extends BillingIntegrationTestBase {

	private static final String OPS = "/api/v1/operations/";
	private static final String ME = "/api/v1/me/application";
	private static final LocalDate TODAY = LocalDate.now();

	@Autowired
	MockMvc mvc;
	@Autowired
	ObjectMapper json;
	@Autowired
	StaffMemberRepository staff;
	@Autowired
	JdbcTemplate jdbc;

	UUID org;
	Cookie owner;
	Cookie doctor;
	StaffMember provider;

	@BeforeEach
	void setUp() {
		org = practice(1).getId();
		owner = memberSession(org, "OWNER");
		doctor = memberSession(org, "PROVIDER");
		UUID user = jdbc.queryForObject("SELECT user_id FROM memberships WHERE organization_id = ? AND role = 'PROVIDER'", UUID.class, org);
		provider = person("Dana", user, true);
	}

	private StaffMember person(String first, UUID user, boolean isProvider) {
		StaffMember m = new StaffMember();
		m.setOrganizationId(org);
		m.setFirstName(first);
		m.setLastName("Reed");
		m.setJobTitle("Physician");
		m.setCategory("Provider");
		m.setProvider(isProvider);
		m.setUserId(user);
		m.setStatus(EmploymentStatus.ACTIVE);
		return TenantContext.callAs(org, () -> staff.saveAndFlush(m));
	}

	private JsonNode call(Cookie who, MockHttpServletRequestBuilder request, Object body, int status) throws Exception {
		if (body != null) {
			request.contentType(MediaType.APPLICATION_JSON).content(body instanceof String s ? s : json.writeValueAsString(body));
		}
		var res = mvc.perform(request.cookie(who)).andReturn().getResponse();
		String text = res.getContentAsString(StandardCharsets.UTF_8);
		assertThat(res.getStatus()).as(text).isEqualTo(status);
		return text.isEmpty() ? null : json.readTree(text);
	}

	private JsonNode entry(Cookie who, String kind, String vals, int status) throws Exception {
		return call(who, post(ME + "/entries"), "{\"kind\":\"" + kind + "\",\"vals\":" + vals + "}", status);
	}

	private static List<String> open(JsonNode view) {
		List<String> out = new ArrayList<>();
		view.get("items").forEach(i -> {
			if (!i.get("done").asBoolean()) {
				out.add(i.get("label").asText());
			}
		});
		return out;
	}

	private JsonNode group(String name) throws Exception {
		return call(owner, post(OPS + "groups"), "{\"name\":\"" + name + "\",\"vals\":{\"taxId\":\"123456789\",\"npi\":\"1234567893\",\"odd\":\"x\"}}", 201);
	}

	private String location(String name, String groupId) throws Exception {
		return call(owner, post(OPS + "locations"), "{\"name\":\"" + name + "\",\"groupId\":" + (groupId == null ? "null" : "\"" + groupId + "\"")
				+ ",\"vals\":{\"street\":\"1 Main St\",\"city\":\"Tampa\",\"state\":\"FL\",\"zip\":\"33601\",\"monday\":\"08:00-17:00\"}}", 201).get("id").asText();
	}

	private ObjectNode answers(String all) {
		ObjectNode a = json.createObjectNode();
		Disclosures.QUESTIONS.forEach(q -> a.putObject(q.key()).put("answer", "ability".equals(q.key()) ? "YES" : all));
		ObjectNode body = json.createObjectNode();
		body.set("answers", a);
		return body.put("signedName", "Dana Reed").put("agree", true);
	}

	@Test
	void groupsAndLocations() throws Exception {
		JsonNode g = group("Reed Medical PLLC");
		assertThat(g.at("/vals/taxId").asText()).isEqualTo("12-3456789");
		assertThat(g.at("/vals").has("odd")).isFalse();
		call(owner, post(OPS + "groups"), "{\"name\":\"reed medical pllc\"}", 409);
		call(owner, post(OPS + "groups"), "{\"name\":\"B\",\"vals\":{\"npi\":\"1234567890\"}}", 400);
		call(owner, post(OPS + "groups"), "{\"name\":\"B\",\"vals\":{\"taxId\":\"12\"}}", 400);
		call(doctor, get(OPS + "groups"), null, 403);
		String place = location("Main office", g.get("id").asText());
		call(owner, post(OPS + "locations"), "{\"name\":\"No address\"}", 400);
		call(owner, delete(OPS + "groups/" + g.get("id").asText()), null, 409);

		Cookie stranger = memberSession(practice(1).getId(), "OWNER");
		assertThat(call(stranger, get(OPS + "groups"), null, 200)).isEmpty();
		call(stranger, put(OPS + "groups/" + g.get("id").asText()), "{\"name\":\"Stolen\"}", 404);
		call(stranger, post(OPS + "locations"), "{\"name\":\"X\",\"groupId\":\"" + g.get("id").asText()
				+ "\",\"vals\":{\"street\":\"1\",\"city\":\"T\",\"state\":\"FL\",\"zip\":\"1\"}}", 400);

		call(doctor, put(ME + "/locations"), "{\"ids\":[\"" + place + "\"]}", 200);
		call(owner, delete(OPS + "locations/" + place), null, 409);
		call(doctor, put(ME + "/locations"), "{\"ids\":[]}", 200);
		call(owner, delete(OPS + "locations/" + place), null, 204);
		call(owner, delete(OPS + "groups/" + g.get("id").asText()), null, 204);
	}

	@Test
	void enrollmentsChooseAGroup() throws Exception {
		String a = group("Group A").get("id").asText();
		String b = group("Group B").get("id").asText();
		String payer = call(owner, get(OPS + "payers"), null, 200).get(0).get("id").asText();
		String start = "{\"staffId\":\"" + provider.getId() + "\",\"payerId\":\"" + payer + "\",\"status\":\"In process\",\"groupId\":\"";
		JsonNode e = call(owner, post(OPS + "enrollments"), start + a + "\"}", 201).get(0);
		assertThat(e.get("groupInfo").asText()).isEqualTo("Group A");
		call(owner, post(OPS + "enrollments"), start + a + "\"}", 409);
		call(owner, post(OPS + "enrollments"), start + b + "\"}", 201);
		call(owner, post(OPS + "enrollments"), start + UUID.randomUUID() + "\"}", 400);
		call(owner, delete(OPS + "groups/" + a), null, 409);
		// A new name shows in the application, and a group that is not active any more stays where it was
		call(owner, put(OPS + "groups/" + a), "{\"name\":\"Group A Renamed\",\"active\":false}", 200);
		JsonNode saved = call(owner, put(OPS + "enrollments/" + e.get("id").asText()), start + a + "\",\"notes\":\"n\"}", 200);
		assertThat(saved.get("groupInfo").asText()).isEqualTo("Group A Renamed");
		String other = call(owner, get(OPS + "payers"), null, 200).get(1).get("id").asText();
		call(owner, post(OPS + "enrollments"), start.replace(payer, other) + a + "\"}", 400);
	}

	@Test
	void findsGapsInTheWorkHistory() throws Exception {
		assertThat(open(call(doctor, get(ME), null, 200))).contains("Work history of the last 5 years");
		LocalDate end = TODAY.minusYears(2);
		entry(doctor, "WORK", "{\"employer\":\"A\",\"title\":\"MD\",\"from\":\"" + TODAY.minusYears(8) + "\",\"to\":\"" + end + "\"}", 200);
		JsonNode v = entry(doctor, "WORK", "{\"employer\":\"B\",\"title\":\"MD\",\"from\":\"" + end.plusDays(90) + "\"}", 200);
		assertThat(v.get("gaps")).hasSize(1);
		assertThat(v.at("/gaps/0/days").asInt()).isEqualTo(90);
		assertThat(open(v)).contains("Work history of the last 5 years");
		v = entry(doctor, "GAP", "{\"from\":\"" + end + "\",\"to\":\"" + end.plusDays(90) + "\",\"explanation\":\"Moved to Florida\"}", 200);
		assertThat(v.at("/gaps/0/explanation").asText()).isEqualTo("Moved to Florida");
		assertThat(open(v)).doesNotContain("Work history of the last 5 years");
		// A shorter job moves the gap: the old explanation no longer covers it
		String b = v.at("/work/1/id").asText();
		v = call(doctor, put(ME + "/entries/" + b), "{\"kind\":\"WORK\",\"vals\":{\"employer\":\"B\",\"title\":\"MD\",\"from\":\"" + end.plusDays(200) + "\"}}", 200);
		assertThat(v.at("/gaps/0/explanation").isNull()).isTrue();
		// 30 days are fine
		v = call(doctor, put(ME + "/entries/" + b), "{\"kind\":\"WORK\",\"vals\":{\"employer\":\"B\",\"title\":\"MD\",\"from\":\"" + end.plusDays(30) + "\"}}", 200);
		assertThat(v.get("gaps")).isEmpty();
		entry(doctor, "WORK", "{\"employer\":\"C\",\"title\":\"MD\",\"from\":\"2020-02-01\",\"to\":\"2020-01-01\"}", 400);
		entry(doctor, "WORK", "{\"employer\":\"C\",\"title\":\"MD\",\"from\":\"2020-13-45\"}", 400);
		entry(doctor, "DETAILS", "{\"gender\":\"x\"}", 400);
	}

	@Test
	void trainingCountsAndANewGraduateHasNoOldGap() throws Exception {
		JsonNode v = call(doctor, get(ME), null, 200);
		LocalDate graduated = TODAY.minusYears(1);
		v = call(doctor, post(ME + "/records"), "{\"tabId\":\"" + tab(v, "edoc") + "\",\"vals\":{\"degree\":\"MD\",\"school\":\"USF\",\"grad\":\"" + graduated + "\",\"ver\":\"2020-01-01\"}}", 200);
		assertThat(v.get("gaps")).hasSize(1);
		assertThat(v.at("/gaps/0/from").asText()).isEqualTo(graduated.toString());
		assertThat(v.at("/gaps/0/current").asBoolean()).isTrue();
		// "Verified on" is for the office: the provider's value is ignored
		assertThat(jdbc.queryForObject("SELECT vals ->> 'ver' FROM ops_tracker_rows WHERE staff_id = ?", String.class, provider.getId())).isNull();
		v = call(doctor, post(ME + "/records"), "{\"tabId\":\"" + tab(v, "eres") + "\",\"vals\":{\"kind\":\"Residency\",\"spec\":\"Cardiology\",\"inst\":\"USF\",\"from\":\"" + graduated.plusDays(20) + "\"}}", 200);
		assertThat(v.get("gaps")).isEmpty();
		assertThat(open(v)).doesNotContain("Work history of the last 5 years", "Education");
	}

	private static String tab(JsonNode view, String code) {
		for (JsonNode t : view.get("records")) {
			if (code.equals(t.get("code").asText())) {
				return t.get("tabId").asText();
			}
		}
		throw new AssertionError("No list " + code);
	}

	@Test
	void theProviderCanNotChangeWhatTheOfficeVerified() throws Exception {
		JsonNode v = call(doctor, get(ME), null, 200);
		String tab = tab(v, "edoc");
		String vals = "{\"degree\":\"MD\",\"school\":\"USF\",\"grad\":\"2010-05-01\"";
		String id = call(owner, post(OPS + "trackers/rows"), "{\"tabId\":\"" + tab + "\",\"staffId\":\"" + provider.getId() + "\",\"vals\":" + vals + ",\"ver\":\"2026-01-05\"}}", 201).get("id").asText();
		call(doctor, put(ME + "/records/" + id), "{\"tabId\":\"" + tab + "\",\"vals\":" + vals + "}}", 409);
		call(doctor, delete(ME + "/records/" + id), null, 409);
		// Not one of the lists of the file
		String cme = jdbc.queryForObject("SELECT id::text FROM ops_tracker_tabs WHERE organization_id = ? AND code = 'con'", String.class, org);
		call(doctor, post(ME + "/records"), "{\"tabId\":\"" + cme + "\",\"vals\":{\"kind\":\"Employment\"}}", 404);
	}

	@Test
	void fillsOnlyEmptyFieldsOfTheRecord() throws Exception {
		call(doctor, put(ME + "/basics"), "{\"npi\":\"1234567890\"}", 400);
		call(doctor, put(ME + "/basics"), "{\"dateOfBirth\":\"" + TODAY + "\"}", 400);
		JsonNode v = call(doctor, put(ME + "/basics"), "{\"npi\":\"1234567893\",\"dateOfBirth\":\"1980-03-04\",\"deaNumber\":\"BR1234563\",\"licenseState\":\"FL\"}", 200);
		assertThat(v.toString()).doesNotContain("BR1234563");
		call(doctor, put(ME + "/basics"), "{\"npi\":\"1234567893\"}", 409);
		v = call(doctor, put(ME + "/basics"), "{\"city\":\"Tampa\"}", 200);
		assertThat(open(v)).contains("DEA expires", "ZIP").doesNotContain("NPI", "City");
		// The office sees who changed what, and nothing that did not change
		JsonNode changes = call(owner, get("/api/v1/providers/" + provider.getId() + "/credential-history"), null, 200);
		assertThat(changes.findValuesAsText("field")).containsExactlyInAnyOrder("NPI", "DEA number", "License state");
	}

	@Test
	void eachPersonOpensOnlyTheirOwnFile() throws Exception {
		StaffMember other = person("Kim", null, true);
		call(doctor, get(OPS + "application/" + other.getId()), null, 403);
		call(doctor, get(OPS + "application"), null, 403);
		call(owner, get(ME), null, 404);
		call(memberSession(practice(1).getId(), "OWNER"), get(OPS + "application/" + provider.getId()), null, 404);
		String theirs = call(owner, post(OPS + "application/" + other.getId() + "/entries"), "{\"kind\":\"REFERENCE\",\"vals\":{\"name\":\"R\",\"relationship\":\"Peer\",\"phone\":\"1\"}}", 200)
				.at("/references/0/id").asText();
		call(doctor, delete(ME + "/entries/" + theirs), null, 404);
		call(doctor, put(ME + "/entries/" + theirs), "{\"kind\":\"REFERENCE\",\"vals\":{\"name\":\"R\",\"relationship\":\"Peer\",\"phone\":\"2\"}}", 404);
		assertThat(call(owner, get(OPS + "application"), null, 200)).hasSize(2);
	}

	@Test
	void onlyTheProviderConfirmsAnswersAndEveryViewIsRecorded() throws Exception {
		String open = OPS + "application/" + provider.getId() + "/disclosures/open";
		// A draft can be incomplete, and nobody else sees it
		ObjectNode half = json.createObjectNode();
		half.putObject("answers").putObject("felony").put("answer", "YES").put("details", "Secret words 77");
		assertThat(call(doctor, put(ME + "/disclosures"), half, 200).get("draft").asBoolean()).isTrue();
		call(owner, post(open), null, 404);
		call(doctor, post(ME + "/disclosures/confirm"), half, 400);

		ObjectNode all = answers("NO");
		((ObjectNode) all.at("/answers/claims")).put("answer", "YES");
		call(doctor, post(ME + "/disclosures/confirm"), all, 400);
		((ObjectNode) all.at("/answers/claims")).putArray("claims").addObject().put("happenedOn", "2021-02-03").put("status", "Settled").put("about", "Delayed diagnosis");
		call(doctor, post(ME + "/disclosures/confirm"), all.deepCopy().put("agree", false), 400);
		JsonNode own = call(doctor, post(ME + "/disclosures/confirm"), all, 200);
		assertThat(own.at("/confirmed/signedName").asText()).isEqualTo("Dana Reed");
		assertThat(own.get("draft").asBoolean()).isFalse();
		assertThat(open(call(doctor, get(ME), null, 200))).doesNotContain("Disclosure questions confirmed");

		// Encrypted in the database
		byte[] stored = jdbc.queryForObject("SELECT answers FROM ops_disclosures WHERE staff_id = ?", byte[].class, provider.getId());
		assertThat(FileCipher.isEncrypted(stored)).isTrue();
		assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain("Delayed");

		// The office: a manager may manage credentialing, but not read the answers
		Cookie manager = memberSession(org, "MANAGER");
		JsonNode file = call(manager, get(OPS + "application/" + provider.getId()), null, 200);
		assertThat(file.get("canReadDisclosures").asBoolean()).isFalse();
		assertThat(file.toString()).doesNotContain("Delayed");
		call(manager, post(open), null, 403);
		JsonNode office = call(owner, post(open), null, 200);
		assertThat(office.at("/answers/claims/claims/0/about").asText()).isEqualTo("Delayed diagnosis");
		assertThat(office.get("views")).hasSize(1);
		assertThat(call(owner, post(open), null, 200).get("views")).hasSize(2);

		// A new draft never changes what was confirmed
		call(doctor, put(ME + "/disclosures"), half, 200);
		assertThat(call(owner, post(open), null, 200).toString()).doesNotContain("Secret words 77");
		call(doctor, post(ME + "/disclosures/confirm"), answers("NO"), 200);
		assertThat(call(owner, post(open), null, 200).get("confirmed")).hasSize(2);
	}

	@Test
	void aNewProviderReachesOneHundredPercentWithoutTheOffice() throws Exception {
		String place = location("Main office", null);
		call(doctor, put(ME + "/basics"), """
				{"dateOfBirth":"1980-03-04","street":"1 A St","city":"Tampa","state":"FL","zip":"33601","mobilePhone":"555","email":"d@example.com","npi":"1234567893",
				"taxonomyCode":"207RC0000X","specialty":"Cardiology","caqhId":"123","licenseNumber":"ME1","licenseState":"FL","licenseExpiresOn":"%s"}""".formatted(TODAY.plusYears(1)), 200);
		call(doctor, put(ME + "/details"), "{\"gender\":\"Female\",\"birthCity\":\"Miami\",\"birthCountry\":\"USA\",\"newPatients\":\"Yes\",\"admitting\":\"Hospitalist group\",\"noDea\":true}", 200);
		JsonNode v = call(doctor, get(ME), null, 200);
		call(doctor, post(ME + "/records"), "{\"tabId\":\"" + tab(v, "edoc") + "\",\"vals\":{\"degree\":\"MD\",\"school\":\"USF\",\"grad\":\"2008-05-01\"}}", 200);
		call(doctor, post(ME + "/records"), "{\"tabId\":\"" + tab(v, "mal") + "\",\"vals\":{\"carrier\":\"C\",\"exp\":\"" + TODAY.plusYears(1) + "\"}}", 200);
		entry(doctor, "WORK", "{\"employer\":\"A\",\"title\":\"MD\",\"from\":\"2009-01-01\"}", 200);
		for (int i = 0; i < 3; i++) {
			entry(doctor, "REFERENCE", "{\"name\":\"R" + i + "\",\"relationship\":\"Peer\",\"email\":\"r@example.com\"}", 200);
		}
		call(doctor, put(ME + "/locations"), "{\"ids\":[\"" + place + "\"]}", 200);
		call(doctor, post(ME + "/disclosures/confirm"), answers("NO"), 200);
		// The compliance page knows it too: no paper is asked for the same thing
		String compliance = call(owner, get(OPS + "compliance/providers"), null, 200).toString();
		assertThat(compliance).doesNotContain("Work history", "eer references");

		call(owner, post(OPS + "application/" + provider.getId() + "/remind"), null, 200);
		assertThat(jdbc.queryForObject("SELECT body FROM automation_emails WHERE organization_id = ?", String.class, org)).contains("Curriculum vitae").doesNotContain("Peer");
		call(owner, post(OPS + "application/" + provider.getId() + "/remind"), null, 409);

		// A diploma attached to its record counts as the diploma
		String degree = "";
		for (JsonNode t : call(doctor, get(ME), null, 200).get("records")) {
			degree = "edoc".equals(t.get("code").asText()) ? t.get("rows").get(0).get("id").asText() : degree;
		}
		assertThat(open(call(doctor, get(ME), null, 200))).contains("Professional school diploma (MD, DO, NP, PA)");
		var attached = mvc.perform(multipart("/api/v1/operations/files").file(new MockMultipartFile("file", "d.pdf", "application/pdf", "%PDF-1.4 x".getBytes())).param("space", "VAULT")
				.param("staffId", provider.getId().toString()).param("category", "Credentialing file").param("docType", "Education · Diploma").param("linkRef", "row:" + degree + ":dip").cookie(owner)).andReturn().getResponse();
		assertThat(attached.getStatus()).as(attached.getContentAsString()).isEqualTo(201);

		for (String type : List.of("Curriculum vitae (CV)", "License copy", "Malpractice certificate of insurance (COI)")) {
			var res = mvc.perform(multipart("/api/v1/me/profile/files").file(new MockMultipartFile("file", "a.pdf", "application/pdf", "%PDF-1.4 x".getBytes())).param("docType", type)
					.param("category", "Credentialing file").cookie(doctor)).andReturn().getResponse();
			assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(201);
		}
		v = call(doctor, get(ME), null, 200);
		assertThat(open(v)).isEmpty();
		assertThat(v.get("percent").asInt()).isEqualTo(100);
	}
}
