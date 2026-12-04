package com.crm.crm_backend.team;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

/**
 * Roles and permissions settings, end to end: an owner narrows a role to some pages and the backend
 * enforces exactly that on the very next request, per practice, with defaults when nothing is saved.
 */
@AutoConfigureMockMvc
class RolePermissionsIntegrationTest extends BillingIntegrationTestBase {

	@Autowired
	MockMvc mvc;
	@Autowired
	ObjectMapper json;

	UUID org;
	Cookie owner;

	@BeforeEach
	void setUp() {
		org = practice(1).getId();
		owner = memberSession(org, "OWNER");
	}

	private ResultActions send(Cookie who, MockHttpServletRequestBuilder req, String body) throws Exception {
		req.cookie(who);
		if (body != null) {
			req.contentType(MediaType.APPLICATION_JSON).content(body);
		}
		return mvc.perform(req);
	}

	private JsonNode body(MvcResult r) throws Exception {
		return json.readTree(r.getResponse().getContentAsString());
	}

	private JsonNode role(JsonNode settings, String role) {
		for (JsonNode r : settings.get("roles")) {
			if (r.get("role").asText().equals(role)) {
				return r;
			}
		}
		throw new AssertionError("no role " + role);
	}

	@Test
	void frontDeskNarrowedToAppointmentsOnly() throws Exception {
		Cookie front = memberSession(org, "FRONT");
		// Default: front desk uses all CRM pages.
		send(front, get("/api/v1/crm/patients"), null).andExpect(status().isOk());
		send(front, get("/api/v1/crm/tasks"), null).andExpect(status().isOk());
		send(front, get("/api/v1/crm/call-analytics"), null).andExpect(status().isOk());

		send(owner, put("/api/v1/team/roles/FRONT"), "{\"permissions\":[\"appointments\",\"timeclock\"]}")
				.andExpect(status().isOk());

		// Same session, next request: only appointments (plus the shared lookups booking needs).
		send(front, get("/api/v1/crm/appointments"), null).andExpect(status().isOk());
		send(front, get("/api/v1/crm/appointments/openings"), null).andExpect(status().isOk());
		send(front, get("/api/v1/crm/providers"), null).andExpect(status().isOk());
		send(front, get("/api/v1/crm/search?q=ab"), null).andExpect(status().isOk());
		send(front, get("/api/v1/crm/patients"), null).andExpect(status().isForbidden());
		send(front, get("/api/v1/crm/tasks"), null).andExpect(status().isForbidden());
		send(front, get("/api/v1/crm/call-analytics"), null).andExpect(status().isForbidden());
		send(front, get("/api/v1/crm/dashboard"), null).andExpect(status().isForbidden());
		send(front, get("/api/v1/operations/folders?space=TRAINING"), null).andExpect(status().isForbidden());

		MvcResult me = send(front, get("/api/v1/auth/me"), null).andExpect(status().isOk()).andReturn();
		List<String> perms = new ArrayList<>();
		body(me).get("permissions").forEach(n -> perms.add(n.asText()));
		assertThat(perms).contains("appointments", "timeclock", "dash", "inbox").doesNotContain("patients", "calls", "team");

		// The settings screen shows the change; reset brings the default back.
		JsonNode settings = body(send(owner, get("/api/v1/team/roles"), null).andExpect(status().isOk()).andReturn());
		JsonNode row = role(settings, "FRONT");
		assertThat(row.get("customized").asBoolean()).isTrue();
		assertThat(row.get("people").asInt()).isEqualTo(1);
		assertThat(row.get("permissions").toString()).isEqualTo("[\"appointments\",\"timeclock\"]");

		send(owner, delete("/api/v1/team/roles/FRONT"), null).andExpect(status().isOk());
		send(front, get("/api/v1/crm/patients"), null).andExpect(status().isOk());
		assertThat(role(body(send(owner, get("/api/v1/team/roles"), null).andReturn()), "FRONT").get("customized").asBoolean()).isFalse();

		MvcResult history = send(owner, get("/api/v1/team/history"), null).andReturn();
		List<String> actions = new ArrayList<>();
		body(history).forEach(a -> actions.add(a.get("action").asText()));
		assertThat(actions).contains("ROLE_PERMISSIONS_CHANGED");
	}

	@Test
	void rolesCanAlsoBeGivenMoreAccess() throws Exception {
		Cookie member = memberSession(org, "MEMBER");
		send(member, get("/api/v1/staff"), null).andExpect(status().isForbidden());
		send(owner, put("/api/v1/team/roles/MEMBER"), "{\"permissions\":[\"staff\",\"timeclock\"]}").andExpect(status().isOk());
		send(member, get("/api/v1/staff"), null).andExpect(status().isOk());
		// Team management and billing never move with page settings.
		send(member, get("/api/v1/team"), null).andExpect(status().isForbidden());
	}

	@Test
	void onlyOwnerAndAdminChangeSettingsAndTheOwnerRoleIsLocked() throws Exception {
		for (String r : List.of("MANAGER", "HR", "FRONT")) {
			Cookie c = memberSession(org, r);
			send(c, get("/api/v1/team/roles"), null).andExpect(status().isForbidden());
			send(c, put("/api/v1/team/roles/MEMBER"), "{\"permissions\":[]}").andExpect(status().isForbidden());
		}
		Cookie admin = memberSession(org, "ADMIN");
		send(admin, put("/api/v1/team/roles/MEMBER"), "{\"permissions\":[\"timeclock\"]}").andExpect(status().isOk());
		send(owner, put("/api/v1/team/roles/OWNER"), "{\"permissions\":[]}").andExpect(status().isForbidden());
		send(owner, put("/api/v1/team/roles/BOSS"), "{\"permissions\":[]}").andExpect(status().isNotFound());
		send(owner, put("/api/v1/team/roles/MEMBER"), "{\"permissions\":[\"billing\"]}").andExpect(status().isBadRequest());

		// An admin who narrows the admin role still keeps team management.
		send(owner, put("/api/v1/team/roles/ADMIN"), "{\"permissions\":[]}").andExpect(status().isOk());
		send(admin, get("/api/v1/team/roles"), null).andExpect(status().isOk());
		send(admin, get("/api/v1/crm/patients"), null).andExpect(status().isForbidden());
	}

	@Test
	void settingsBelongToOnePractice() throws Exception {
		UUID other = practice(1).getId();
		Cookie otherFront = memberSession(other, "FRONT");
		send(owner, put("/api/v1/team/roles/FRONT"), "{\"permissions\":[]}").andExpect(status().isOk());
		send(otherFront, get("/api/v1/crm/patients"), null).andExpect(status().isOk());
		send(memberSession(org, "FRONT"), get("/api/v1/crm/patients"), null).andExpect(status().isForbidden());
	}

	@Test
	void settingsScreenListsGroupsAndDefaults() throws Exception {
		JsonNode s = body(send(owner, get("/api/v1/team/roles"), null).andExpect(status().isOk()).andReturn());
		assertThat(s.get("groups").size()).isGreaterThanOrEqualTo(4);
		assertThat(role(s, "OWNER").get("locked").asBoolean()).isTrue();
		assertThat(role(s, "HR").get("permissions").toString()).contains("staff").doesNotContain("appointments");
		assertThat(s.get("ownerAdminOnly").toString()).contains("team", "billing");
		send(owner, get("/api/v1/team/roles"), null).andExpect(jsonPath("$.roles.length()").value(10));
	}
}
