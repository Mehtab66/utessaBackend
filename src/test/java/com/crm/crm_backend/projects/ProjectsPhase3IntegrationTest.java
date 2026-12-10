package com.crm.crm_backend.projects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.domain.OrgRole;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.shared.security.JwtService;
import com.crm.crm_backend.shared.security.SessionCookieService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

/** Projects Phase 3: calendar, timeline/deps, workload, time, filters, custom fields, statuses, reports/export. */
@AutoConfigureMockMvc
class ProjectsPhase3IntegrationTest extends BillingIntegrationTestBase {

	@Autowired MockMvc mvc;
	@Autowired JwtService jwt;
	@Autowired ObjectMapper json;
	@Autowired UserRepository users;
	@Autowired MembershipRepository memberships;

	UUID org;
	Person owner;

	record Person(UUID id, Cookie session, String name) {
	}

	@BeforeEach
	void setUp() throws Exception {
		org = practice(1).getId();
		owner = person(org, "OWNER", "Olivia Owner");
		ok(owner, put("/api/v1/projects/settings"),
				"{\"timezone\":\"" + java.time.ZoneId.systemDefault().getId() + "\",\"defaultHourlyCents\":7500}");
	}

	private Person person(UUID orgId, String role, String name) {
		User u = new User();
		u.setEmail(role.toLowerCase() + "-" + UUID.randomUUID() + "@example.test");
		u.setPasswordHash("x");
		u.setFullName(name);
		u.setEmailVerified(true);
		u = users.saveAndFlush(u);
		Membership m = new Membership();
		m.setUserId(u.getId());
		m.setOrganizationId(orgId);
		m.setRole(OrgRole.valueOf(role));
		memberships.saveAndFlush(m);
		String token = jwt.generateToken(u.getId(), orgId, u.getEmail(), role, true, false);
		return new Person(u.getId(), new Cookie(SessionCookieService.COOKIE_NAME, token), name);
	}

	private ResultActions send(Person who, MockHttpServletRequestBuilder req, String body) throws Exception {
		req.cookie(who.session());
		if (body != null) {
			req.contentType(MediaType.APPLICATION_JSON).content(body);
		}
		return mvc.perform(req);
	}

	private JsonNode body(MvcResult r) throws Exception {
		return json.readTree(r.getResponse().getContentAsString());
	}

	private JsonNode ok(Person who, MockHttpServletRequestBuilder req, String body) throws Exception {
		return body(send(who, req, body).andExpect(status().is2xxSuccessful()).andReturn());
	}

	private String project(Person who, String name) throws Exception {
		return ok(who, post("/api/v1/projects"), "{\"name\":\"" + name + "\"}").get("project").get("id").asText();
	}

	@Test
	void calendarTimelineDepsAndTime() throws Exception {
		String pid = project(owner, "Phase3 Clinic");
		LocalDate due = LocalDate.now().plusDays(2);
		JsonNode t1 = ok(owner, post("/api/v1/projects/" + pid + "/tasks"),
				"{\"title\":\"Prep room\",\"startDate\":\"" + LocalDate.now() + "\",\"dueDate\":\"" + due + "\",\"priority\":\"STAT\"}");
		JsonNode t2 = ok(owner, post("/api/v1/projects/" + pid + "/tasks"),
				"{\"title\":\"Clean room\",\"startDate\":\"" + due + "\",\"dueDate\":\"" + due.plusDays(1) + "\"}");
		String a = t1.get("task").get("id").asText();
		String b = t2.get("task").get("id").asText();

		JsonNode cal = ok(owner, get("/api/v1/projects/views/calendar")
				.param("from", LocalDate.now().toString())
				.param("to", due.plusDays(7).toString()), null);
		assertThat(cal.toString()).contains("Prep room");

		JsonNode timeline = ok(owner, get("/api/v1/projects/" + pid + "/timeline"), null);
		assertThat(timeline.get("tasks").size()).isGreaterThanOrEqualTo(2);

		JsonNode withDep = ok(owner, post("/api/v1/projects/" + pid + "/deps"),
				"{\"predecessorId\":\"" + a + "\",\"successorId\":\"" + b + "\",\"kind\":\"FS\"}");
		assertThat(withDep.get("deps").size()).isEqualTo(1);

		JsonNode time = ok(owner, post("/api/v1/projects/time"),
				"{\"taskId\":\"" + a + "\",\"workDate\":\"" + LocalDate.now() + "\",\"minutes\":45,\"note\":\"Setup\",\"billable\":true}");
		assertThat(time.get("minutes").asInt()).isEqualTo(45);

		JsonNode logged = ok(owner, get("/api/v1/projects/tasks/" + a + "/time"), null);
		assertThat(logged.size()).isEqualTo(1);

		JsonNode workload = ok(owner, get("/api/v1/projects/views/workload")
				.param("from", LocalDate.now().withDayOfMonth(1).toString())
				.param("to", LocalDate.now().plusMonths(1).withDayOfMonth(1).minusDays(1).toString()), null);
		assertThat(workload.get("people").isArray()).isTrue();
	}

	@Test
	void filtersCustomFieldsStatusesReportsExport() throws Exception {
		String pid = project(owner, "Reports Home");
		JsonNode task = ok(owner, post("/api/v1/projects/" + pid + "/tasks"),
				"{\"title\":\"Export me\",\"priority\":\"HIGH\"}");
		String tid = task.get("task").get("id").asText();

		JsonNode filter = ok(owner, post("/api/v1/projects/filters"),
				"{\"name\":\"High priority\",\"scope\":\"TASKS\",\"queryJson\":\"{\\\"priority\\\":\\\"HIGH\\\"}\",\"shared\":true}");
		assertThat(filter.get("name").asText()).isEqualTo("High priority");
		assertThat(ok(owner, get("/api/v1/projects/filters"), null).size()).isGreaterThanOrEqualTo(1);

		JsonNode field = ok(owner, post("/api/v1/projects/custom-fields"),
				"{\"name\":\"Room\",\"fieldKey\":\"room\",\"kind\":\"TEXT\",\"appliesTo\":\"TASK\",\"required\":false,\"active\":true}");
		String fid = field.get("id").asText();
		JsonNode values = ok(owner, put("/api/v1/projects/custom-values/TASK/" + tid),
				"[{\"fieldId\":\"" + fid + "\",\"text\":\"Exam 2\"}]");
		assertThat(values.get(0).get("text").asText()).isEqualTo("Exam 2");

		JsonNode statuses = ok(owner, put("/api/v1/projects/" + pid + "/statuses"),
				"{\"statuses\":[{\"name\":\"Intake\",\"tone\":\"blue\",\"done\":false},{\"name\":\"Done\",\"tone\":\"green\",\"done\":true}]}");
		assertThat(statuses.size()).isEqualTo(2);

		JsonNode dash = ok(owner, get("/api/v1/projects/reports/dashboard"), null);
		assertThat(dash.get("projectsActive").asLong()).isGreaterThanOrEqualTo(1);

		JsonNode report = ok(owner, get("/api/v1/projects/reports/by-project"), null);
		assertThat(report.isArray()).isTrue();

		MvcResult csv = send(owner, get("/api/v1/projects/export").param("type", "tasks").param("format", "csv"), null)
				.andExpect(status().is2xxSuccessful()).andReturn();
		assertThat(csv.getResponse().getContentAsString()).contains("Export me");

		MvcResult xlsx = send(owner, get("/api/v1/projects/export").param("type", "report").param("format", "xlsx"), null)
				.andExpect(status().is2xxSuccessful()).andReturn();
		assertThat(xlsx.getResponse().getContentAsByteArray().length).isGreaterThan(100);

		MvcResult pdf = send(owner, get("/api/v1/projects/export").param("type", "report").param("format", "pdf"), null)
				.andExpect(status().is2xxSuccessful()).andReturn();
		assertThat(pdf.getResponse().getContentAsByteArray().length).isGreaterThan(100);

		ok(owner, delete("/api/v1/projects/filters/" + filter.get("id").asText()), null);
		ok(owner, delete("/api/v1/projects/custom-fields/" + fid), null);
	}
}
