package com.crm.crm_backend.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.UUID;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.domain.OrgRole;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.shared.security.SessionCookieService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Practice tools: directory, and the AI tools' checks (no real AI calls). */
@AutoConfigureMockMvc
class PracticeToolsIntegrationTest extends BillingIntegrationTestBase {

	static final String PASSWORD = "secret-pass-1";

	@Autowired
	MockMvc mvc;
	@Autowired
	ObjectMapper json;
	@Autowired
	UserRepository users;
	@Autowired
	MembershipRepository memberships;
	@Autowired
	JdbcTemplate jdbc;
	@Autowired
	PasswordEncoder encoder;

	UUID org;

	record Person(UUID id, String email) {
	}

	@BeforeEach
	void setUp() {
		org = practice(1).getId();
	}

	private Person person(OrgRole role) {
		User u = new User();
		u.setEmail(role.name().toLowerCase() + "-" + UUID.randomUUID() + "@example.test");
		u.setPasswordHash(encoder.encode(PASSWORD));
		u.setFullName(role.name() + " Person");
		u.setEmailVerified(true);
		u = users.saveAndFlush(u);
		Membership m = new Membership();
		m.setUserId(u.getId());
		m.setOrganizationId(org);
		m.setRole(role);
		memberships.saveAndFlush(m);
		return new Person(u.getId(), u.getEmail());
	}

	private MvcResult loginRaw(Person who) throws Exception {
		return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + who.email() + "\",\"password\":\"" + PASSWORD + "\"}")).andExpect(status().isOk()).andReturn();
	}

	private Cookie login(Person who) throws Exception {
		return loginRaw(who).getResponse().getCookie(SessionCookieService.COOKIE_NAME);
	}

	private ResultActions send(Cookie who, MockHttpServletRequestBuilder req, String body) throws Exception {
		if (who != null) {
			req.cookie(who);
		}
		if (body != null) {
			req.contentType(MediaType.APPLICATION_JSON).content(body);
		}
		return mvc.perform(req);
	}

	private JsonNode ok(Cookie who, MockHttpServletRequestBuilder req, String body) throws Exception {
		String text = send(who, req, body).andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString();
		return text.isEmpty() ? null : json.readTree(text);
	}

	@Test
	void directoryListsOutsideContactsAndRecordsAndOnlyTheAdderOrAdminCanChangeThem() throws Exception {
		Person owner = person(OrgRole.OWNER);
		Person front = person(OrgRole.FRONT);
		Person other = person(OrgRole.FRONT);
		Cookie o = login(owner), f = login(front), x = login(other);

		// Validation
		send(f, post("/api/v1/tools/directory/contacts"), "{\"name\":\"\",\"category\":\"LAB\",\"phone\":\"555\"}").andExpect(status().isBadRequest());
		send(f, post("/api/v1/tools/directory/contacts"), "{\"name\":\"Quest\",\"category\":\"NOPE\",\"phone\":\"555\"}").andExpect(status().isBadRequest());
		send(f, post("/api/v1/tools/directory/contacts"), "{\"name\":\"Quest\",\"category\":\"LAB\"}").andExpect(status().isBadRequest());

		JsonNode c = ok(f, post("/api/v1/tools/directory/contacts"),
				"{\"name\":\"Quest Diagnostics\",\"category\":\"LAB\",\"phone\":\"5551234567\",\"fax\":\"5557654321\",\"notes\":\"Acct 42\"}");
		String id = c.get("id").asText();
		assertThat(c.get("createdByName").asText()).isEqualTo("FRONT Person");

		// A staff record shows with work contacts only
		UUID staffId = UUID.randomUUID();
		jdbc.update("INSERT INTO staff_members (id, organization_id, first_name, last_name, job_title, category, is_provider, status, email, work_phone, mobile_phone, personal_email) "
				+ "VALUES (?,?,?,?,?,?,false,'ACTIVE',?,?,?,?)", staffId, org, "Nia", "Desk", "Front desk", "Administrative", "nia@practice.test", "5550001111", "5559998888", "nia@home.test");
		JsonNode list = ok(x, get("/api/v1/tools/directory"), null);
		JsonNode lab = find(list, "c:" + id);
		JsonNode nia = find(list, "s:" + staffId);
		assertThat(lab.get("editable").asBoolean()).isFalse();
		assertThat(nia.get("phone").asText()).isEqualTo("5550001111");
		assertThat(list.toString()).doesNotContain("5559998888").doesNotContain("nia@home.test");
		assertThat(find(ok(f, get("/api/v1/tools/directory"), null), "c:" + id).get("editable").asBoolean()).isTrue();

		// Another front-desk person can't change it; the owner and the adder can
		String upd = "{\"name\":\"Quest Labs\",\"category\":\"LAB\",\"phone\":\"5551234567\",\"favorite\":true}";
		send(x, put("/api/v1/tools/directory/contacts/" + id), upd).andExpect(status().isForbidden());
		send(x, delete("/api/v1/tools/directory/contacts/" + id), null).andExpect(status().isForbidden());
		assertThat(ok(o, put("/api/v1/tools/directory/contacts/" + id), upd).get("favorite").asBoolean()).isTrue();
		send(f, delete("/api/v1/tools/directory/contacts/" + id), null).andExpect(status().isNoContent());
		send(f, get("/api/v1/tools/directory/contacts/" + id), null).andExpect(status().isNotFound());

		// Another practice can't see or touch it
		JsonNode mine = ok(o, post("/api/v1/tools/directory/contacts"), "{\"name\":\"CVS\",\"category\":\"PHARMACY\",\"fax\":\"5550002222\"}");
		UUID otherOrg = practice(1).getId();
		UUID saved = org;
		org = otherOrg;
		Cookie stranger = login(person(OrgRole.OWNER));
		org = saved;
		send(stranger, get("/api/v1/tools/directory/contacts/" + mine.get("id").asText()), null).andExpect(status().isNotFound());
		send(stranger, delete("/api/v1/tools/directory/contacts/" + mine.get("id").asText()), null).andExpect(status().isNotFound());
		assertThat(ok(stranger, get("/api/v1/tools/directory"), null).toString()).doesNotContain("CVS");
	}

	@Test
	void aiToolsNeedTheBaaAndCheckRequestsBeforeCallingTheAi() throws Exception {
		Person owner = person(OrgRole.OWNER);
		Person front = person(OrgRole.FRONT);
		Cookie o = login(owner), f = login(front);
		JsonNode st = ok(f, get("/api/v1/tools/ai-status"), null);
		assertThat(st.get("baaConfirmed").asBoolean()).isFalse();
		assertThat(st.get("canConfirmBaa").asBoolean()).isFalse();
		assertThat(ok(o, get("/api/v1/tools/ai-status"), null).get("canConfirmBaa").asBoolean()).isTrue();

		// Without the BAA (or without a key) nothing reaches the AI
		int code = send(f, post("/api/v1/tools/writer/draft"), "{\"kind\":\"EMAIL\",\"instructions\":\"Hello\"}").andReturn().getResponse().getStatus();
		assertThat(code).isIn(400, 403);
		send(f, put("/api/v1/tools/ai-baa"), "{\"confirmed\":true}").andExpect(status().isForbidden());
		assertThat(ok(o, put("/api/v1/tools/ai-baa"), "{\"confirmed\":true}").get("baaConfirmed").asBoolean()).isTrue();
		// The calendar settings are left alone (Google stays on, its default)
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cal_settings WHERE organization_id = ? AND NOT google_enabled", Integer.class, org)).isZero();

		// Checked before the AI is called
		send(f, post("/api/v1/tools/writer/draft"), "{\"kind\":\"NOPE\"}").andExpect(status().isBadRequest());
		send(f, post("/api/v1/tools/writer/draft"), "{\"kind\":\"OTHER\",\"instructions\":\" \"}").andExpect(status().isBadRequest());
		send(f, post("/api/v1/tools/writer/draft"), "{\"kind\":\"EMAIL\",\"patientId\":\"" + UUID.randomUUID() + "\"}").andExpect(status().isNotFound());
		send(f, post("/api/v1/tools/writer/revise"), "{\"text\":\"Hi\",\"how\":\"TRANSLATE\"}").andExpect(status().isBadRequest());
		send(f, post("/api/v1/tools/writer/revise"), "{\"text\":\"\",\"how\":\"SHORTER\"}").andExpect(status().isBadRequest());
		mvc.perform(multipart("/api/v1/tools/reader").file(new org.springframework.mock.web.MockMultipartFile("file", "x.exe", "application/pdf", "MZ-not-a-pdf".getBytes()))
				.cookie(f)).andExpect(status().isBadRequest());

		// Drafts are private to the writer
		UUID draft = UUID.randomUUID();
		jdbc.update("INSERT INTO ai_drafts (id, organization_id, user_id, kind, title, body) VALUES (?,?,?,?,?,?)", draft, org, front.id(), "EMAIL", "Email", "Body");
		assertThat(ok(f, get("/api/v1/tools/writer/drafts"), null).size()).isEqualTo(1);
		assertThat(ok(o, get("/api/v1/tools/writer/drafts"), null).size()).isZero();
		send(o, delete("/api/v1/tools/writer/drafts/" + draft), null).andExpect(status().isNotFound());
		send(f, delete("/api/v1/tools/writer/drafts/" + draft), null).andExpect(status().isNoContent());

		// Removing the BAA stops the tools again
		assertThat(ok(o, put("/api/v1/tools/ai-baa"), "{\"confirmed\":false}").get("baaConfirmed").asBoolean()).isFalse();
	}

	@Test
	void anyoneCanReportReviewersSeeEverythingAndReportsCloseOnlyWithActions() throws Exception {
		Person owner = person(OrgRole.OWNER);
		Person manager = person(OrgRole.MANAGER);
		Person front = person(OrgRole.FRONT);
		Person other = person(OrgRole.FRONT);
		Cookie o = login(owner), m = login(manager), f = login(front), x = login(other);
		String when = Instant.now().minusSeconds(3600).toString();

		send(f, post("/api/v1/tools/incidents"), "{\"type\":\"NOPE\",\"severity\":\"MINOR\",\"title\":\"t\",\"description\":\"d\",\"occurredAt\":\"" + when + "\"}").andExpect(status().isBadRequest());
		send(f, post("/api/v1/tools/incidents"), "{\"type\":\"FALL\",\"severity\":\"MINOR\",\"title\":\"t\",\"description\":\" \",\"occurredAt\":\"" + when + "\"}").andExpect(status().isBadRequest());
		send(f, post("/api/v1/tools/incidents"), "{\"type\":\"FALL\",\"severity\":\"MINOR\",\"title\":\"t\",\"description\":\"d\",\"occurredAt\":\"" + Instant.now().plusSeconds(86400) + "\"}").andExpect(status().isBadRequest());

		JsonNode a = ok(f, post("/api/v1/tools/incidents"), "{\"type\":\"NEEDLESTICK\",\"severity\":\"MINOR\",\"title\":\"Needle stick in room 2\",\"description\":\"Stuck by a used needle while recapping.\",\"occurredAt\":\"" + when + "\",\"discoveredOn\":\"2026-12-01\"}");
		assertThat(a.get("number").asInt()).isEqualTo(1);
		assertThat(a.get("yours").asBoolean()).isTrue();
		assertThat(a.get("oshaRecordable").asBoolean()).isTrue();
		assertThat(a.get("deadlines").toString()).contains("OSHA 300 log").contains("2026-12-08").contains("sharps injury log");
		JsonNode b = ok(x, post("/api/v1/tools/incidents"), "{\"type\":\"PRIVACY\",\"severity\":\"MODERATE\",\"title\":\"Fax sent to wrong number\",\"description\":\"Lab results faxed to the wrong office.\",\"occurredAt\":\"" + when + "\",\"discoveredOn\":\"2026-12-01\",\"anonymous\":true}");
		assertThat(b.get("number").asInt()).isEqualTo(2);
		assertThat(b.get("reporterName").isNull()).isTrue();
		String aId = a.get("id").asText(), bId = b.get("id").asText();

		// Reporters see only their own named reports; anonymous ones can't be traced back
		assertThat(ok(f, get("/api/v1/tools/incidents"), null).get("rows").size()).isEqualTo(1);
		assertThat(ok(x, get("/api/v1/tools/incidents"), null).get("rows").size()).isZero();
		send(x, get("/api/v1/tools/incidents/" + aId), null).andExpect(status().isNotFound());
		send(x, get("/api/v1/tools/incidents/" + bId), null).andExpect(status().isNotFound());
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM incident_reports WHERE id = ?::uuid AND reported_by IS NULL AND reporter_name IS NULL", Integer.class, bId)).isEqualTo(1);
		// The bell: reviewers get new reports and near deadlines, others get nothing
		JsonNode alerts = ok(m, get("/api/v1/tools/incidents/alerts"), null);
		assertThat(alerts.toString()).contains("\"kind\":\"NEW\"").contains("\"kind\":\"DEADLINE\"");
		assertThat(ok(f, get("/api/v1/tools/incidents/alerts"), null).size()).isZero();
		JsonNode all = ok(m, get("/api/v1/tools/incidents"), null);
		assertThat(all.get("reviewer").asBoolean()).isTrue();
		assertThat(all.get("rows").size()).isEqualTo(2);

		// Reviewing: reporters can't, reviewers can; HIPAA deadlines follow the count of people affected
		send(f, put("/api/v1/tools/incidents/" + aId), "{\"status\":\"CLOSED\"}").andExpect(status().isForbidden());
		JsonNode rb = ok(m, put("/api/v1/tools/incidents/" + bId), "{\"status\":\"REVIEWING\",\"peopleAffected\":3,\"assignedTo\":\"" + owner.id() + "\"}");
		assertThat(rb.get("hipaaBreach").asBoolean()).isTrue();
		assertThat(rb.get("assignedName").asText()).isEqualTo("OWNER Person");
		assertThat(rb.get("deadlines").toString()).contains("2027-01-30").contains("2027-03-01");
		assertThat(ok(m, put("/api/v1/tools/incidents/" + bId), "{\"peopleAffected\":600}").get("deadlines").toString()).contains("HHS and local media");
		send(m, put("/api/v1/tools/incidents/" + bId), "{\"assignedTo\":\"" + UUID.randomUUID() + "\"}").andExpect(status().isBadRequest());

		// Closing needs what was done about it
		send(o, put("/api/v1/tools/incidents/" + aId), "{\"status\":\"CLOSED\"}").andExpect(status().isBadRequest());
		JsonNode closed = ok(o, put("/api/v1/tools/incidents/" + aId), "{\"status\":\"CLOSED\",\"rootCause\":\"Recapping\",\"correctiveActions\":\"Retrained staff; no recapping.\"}");
		assertThat(closed.get("status").asText()).isEqualTo("CLOSED");
		assertThat(closed.get("closedByName").asText()).isEqualTo("OWNER Person");
		assertThat(closed.get("deadlines").size()).isEqualTo(2);
		assertThat(ok(o, get("/api/v1/tools/incidents"), null).get("rows").get(0).toString()).contains("\"nextDeadline\":null");

		// The reporter can add information; the timeline keeps every step
		JsonNode noted = ok(f, post("/api/v1/tools/incidents/" + aId + "/notes"), "{\"body\":\"Seen at urgent care.\"}");
		assertThat(noted.get("updates").size()).isEqualTo(3);
		assertThat(noted.get("updates").get(1).get("body").asText()).contains("Closed");
		send(x, post("/api/v1/tools/incidents/" + aId + "/notes"), "{\"body\":\"Hi\"}").andExpect(status().isNotFound());

		// Another practice sees nothing
		UUID saved = org;
		org = practice(1).getId();
		Cookie stranger = login(person(OrgRole.OWNER));
		org = saved;
		send(stranger, get("/api/v1/tools/incidents/" + aId), null).andExpect(status().isNotFound());
		assertThat(ok(stranger, get("/api/v1/tools/incidents"), null).get("rows").size()).isZero();
	}

	private static JsonNode find(JsonNode list, String id) {
		for (JsonNode n : list) {
			if (id.equals(n.get("id").asText())) {
				return n;
			}
		}
		throw new AssertionError("Not in the directory: " + id);
	}
}
