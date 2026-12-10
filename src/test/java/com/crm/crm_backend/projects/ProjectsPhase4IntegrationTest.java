package com.crm.crm_backend.projects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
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
import com.crm.crm_backend.projects.application.AutomationService;
import com.crm.crm_backend.shared.security.JwtService;
import com.crm.crm_backend.shared.security.SessionCookieService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

/** Projects Phase 4: automation rules, approvals, CSV import, AI summaries, templates. */
@AutoConfigureMockMvc
class ProjectsPhase4IntegrationTest extends BillingIntegrationTestBase {

	@Autowired MockMvc mvc;
	@Autowired JwtService jwt;
	@Autowired ObjectMapper json;
	@Autowired UserRepository users;
	@Autowired MembershipRepository memberships;
	@Autowired AutomationService automation;

	UUID org;
	Person owner;

	record Person(UUID id, Cookie session, String name) {
	}

	@BeforeEach
	void setUp() throws Exception {
		org = practice(1).getId();
		owner = person(org, "OWNER", "Olivia Owner");
		ok(owner, put("/api/v1/projects/settings"),
				"{\"timezone\":\"" + java.time.ZoneId.systemDefault().getId()
						+ "\",\"aiTaskSummaries\":true,\"aiDeadlineWarnings\":true,\"dailySummaryEmail\":true,\"dailySummaryHour\":0}");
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
	void ruleCreatesFollowUpAndApprovalFlow() throws Exception {
		String pid = project(owner, "Auto Clinic");
		JsonNode rule = ok(owner, post("/api/v1/projects/automation/rules"),
				"{\"name\":\"STAT follow-up\",\"active\":true,\"triggerType\":\"TASK_STAT\",\"triggerJson\":\"{}\","
						+ "\"actionType\":\"CREATE_FOLLOWUP\",\"actionJson\":\"{\\\"title\\\":\\\"STAT follow-up\\\",\\\"dueInDays\\\":2}\","
						+ "\"requireApproval\":false}");
		assertThat(rule.get("name").asText()).isEqualTo("STAT follow-up");

		JsonNode created = ok(owner, post("/api/v1/projects/" + pid + "/tasks"),
				"{\"title\":\"Crash cart\",\"priority\":\"STAT\"}");
		String tid = created.get("task").get("id").asText();

		JsonNode detail = ok(owner, get("/api/v1/projects/" + pid), null);
		assertThat(detail.get("tasks").toString()).contains("STAT follow-up");

		JsonNode approvalRule = ok(owner, post("/api/v1/projects/automation/rules"),
				"{\"name\":\"Done needs OK\",\"active\":true,\"triggerType\":\"TASK_DONE\",\"triggerJson\":\"{}\","
						+ "\"actionType\":\"NOTIFY_LEADS\",\"actionJson\":\"{}\",\"requireApproval\":true}");

		JsonNode statuses = ok(owner, get("/api/v1/projects/" + pid + "/statuses"), null);
		String doneId = null;
		for (JsonNode s : statuses) {
			if (s.get("done").asBoolean()) {
				doneId = s.get("id").asText();
				break;
			}
		}
		assertThat(doneId).isNotNull();
		ok(owner, put("/api/v1/projects/tasks/" + tid),
				"{\"title\":\"Crash cart\",\"priority\":\"STAT\",\"statusId\":\"" + doneId + "\"}");

		JsonNode pending = ok(owner, get("/api/v1/projects/approvals").param("status", "PENDING"), null);
		assertThat(pending.size()).isGreaterThanOrEqualTo(1);
		String aid = pending.get(0).get("id").asText();
		JsonNode approved = ok(owner, post("/api/v1/projects/approvals/" + aid + "/approve"), "{}");
		assertThat(approved.get("status").asText()).isEqualTo("APPROVED");

		ok(owner, delete("/api/v1/projects/automation/rules/" + rule.get("id").asText()), null);
		ok(owner, delete("/api/v1/projects/automation/rules/" + approvalRule.get("id").asText()), null);
	}

	@Test
	void csvImportAiAndBuiltinTemplates() throws Exception {
		String pid = project(owner, "Import Home");
		MockMultipartFile file = new MockMultipartFile("file", "tasks.csv", "text/csv",
				"title,notes,priority,dueDate,clinical\nRestock gauze,Shelf A,HIGH,,false\n".getBytes(StandardCharsets.UTF_8));
		MvcResult imported = mvc.perform(multipart("/api/v1/projects/" + pid + "/import/tasks").file(file).cookie(owner.session()))
				.andExpect(status().is2xxSuccessful()).andReturn();
		JsonNode job = json.readTree(imported.getResponse().getContentAsString());
		assertThat(job.get("successCount").asInt()).isEqualTo(1);

		JsonNode detail = ok(owner, get("/api/v1/projects/" + pid), null);
		String tid = detail.get("tasks").get(0).get("id").asText();

		JsonNode summary = ok(owner, post("/api/v1/projects/tasks/" + tid + "/ai/summary"), null);
		assertThat(summary.get("summaryText").asText()).isNotBlank();
		JsonNode risk = ok(owner, post("/api/v1/projects/tasks/" + tid + "/ai/deadline-risk"), null);
		assertThat(risk.get("riskLevel").asText()).isIn("LOW", "MED", "HIGH");

		JsonNode templates = ok(owner, get("/api/v1/projects/templates"), null);
		assertThat(templates.toString()).contains("hipaa-breach-response");
		assertThat(templates.toString()).contains("crash-cart-restock");
		assertThat(templates.toString()).contains("vaccine-fridge");
		assertThat(templates.toString()).contains("referral-intake");

		automation.sendDailySummaries();
	}
}
