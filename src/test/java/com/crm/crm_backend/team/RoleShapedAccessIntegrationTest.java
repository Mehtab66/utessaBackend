package com.crm.crm_backend.team;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

/**
 * The app is shaped by the role: /auth/me says what the person may open (and follows role edits at
 * once for people already on that role), and the Home summary only holds numbers and alerts from
 * pages the role can open.
 */
@AutoConfigureMockMvc
class RoleShapedAccessIntegrationTest extends BillingIntegrationTestBase {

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

	private JsonNode getJson(Cookie who, String url) throws Exception {
		String body = mvc.perform(get(url).cookie(who)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		return json.readTree(body);
	}

	private void setRolePages(String role, String... pages) throws Exception {
		mvc.perform(put("/api/v1/team/roles/" + role).cookie(owner).contentType(MediaType.APPLICATION_JSON)
				.content(json.writeValueAsString(java.util.Map.of("permissions", List.of(pages)))))
				.andExpect(status().isOk());
	}

	private static List<String> texts(JsonNode array) {
		List<String> out = new ArrayList<>();
		array.forEach(n -> out.add(n.asText()));
		return out;
	}

	@Test
	void roleEditReachesPeopleAlreadyOnThatRole() throws Exception {
		Cookie member = memberSession(org, "MEMBER");
		setRolePages("MEMBER", "inventory");
		assertThat(texts(getJson(member, "/api/v1/auth/me").get("permissions"))).contains("inventory").doesNotContain("vendors");
		mvc.perform(get("/api/v1/vendors").cookie(member)).andExpect(status().isForbidden());

		// The owner adds a page: the existing member gets it on the next request, without signing in again.
		setRolePages("MEMBER", "inventory", "vendors");
		assertThat(texts(getJson(member, "/api/v1/auth/me").get("permissions"))).contains("inventory", "vendors");

		// And loses it again just as fast.
		setRolePages("MEMBER", "inventory");
		assertThat(texts(getJson(member, "/api/v1/auth/me").get("permissions"))).doesNotContain("vendors");
	}

	@Test
	void meListsTheModulesThePlanAllows() throws Exception {
		JsonNode me = getJson(owner, "/api/v1/auth/me");
		// A practice on its free trial may use every module it turned on.
		assertThat(texts(me.get("entitledModules"))).containsExactlyInAnyOrder("crm", "ops", "mkt", "tc", "pm");
	}

	@Test
	void inventoryOnlyRoleSeesOnlyInventoryOnHome() throws Exception {
		Cookie clerk = memberSession(org, "MEMBER");
		setRolePages("MEMBER", "inventory");
		JsonNode s = getJson(clerk, "/api/v1/dashboard/summary");

		assertThat(s.get("inventoryItems").isNull()).isFalse();
		assertThat(s.get("inventoryLowStock").isNull()).isFalse();
		assertThat(s.get("inventoryOpenRequests").isNull()).isFalse();
		// Nothing from CRM, providers, staff or vendors.
		for (String hidden : List.of("activePatientLeads", "openLeadFollowUps", "providerCount", "staffOnboarding",
				"expiringLicenses", "vendorsNeedingBaa")) {
			assertThat(s.get(hidden).isNull()).as(hidden).isTrue();
		}
		for (JsonNode a : s.get("attention")) {
			String meta = a.get("meta").asText();
			assertThat(meta).isIn("Inventory", "No urgent items right now");
		}
	}

	@Test
	void ownerSeesEveryNumberOnHome() throws Exception {
		JsonNode s = getJson(owner, "/api/v1/dashboard/summary");
		for (String field : List.of("activePatientLeads", "openLeadFollowUps", "providerCount", "staffOnboarding",
				"expiringLicenses", "vendorsNeedingBaa", "inventoryItems", "inventoryLowStock", "inventoryOpenRequests")) {
			assertThat(s.get(field).isNull()).as(field).isFalse();
		}
	}

	@Test
	void frontDeskSeesCrmNumbersButNotOperations() throws Exception {
		Cookie front = memberSession(org, "FRONT");
		JsonNode s = getJson(front, "/api/v1/dashboard/summary");
		assertThat(s.get("activePatientLeads").isNull()).isFalse();
		assertThat(s.get("providerCount").isNull()).isTrue();
		assertThat(s.get("vendorsNeedingBaa").isNull()).isTrue();
		assertThat(s.get("staffOnboarding").isNull()).isTrue();
	}
	@Test
	void vaultOnlyRoleCanReadTheNamesItFilesUnder() throws Exception {
		Cookie keeper = memberSession(org, "MEMBER");
		setRolePages("MEMBER", "docvault");
		mvc.perform(get("/api/v1/staff").cookie(keeper)).andExpect(status().isOk());
		mvc.perform(get("/api/v1/providers").cookie(keeper)).andExpect(status().isOk());
		mvc.perform(get("/api/v1/operations/files?space=VAULT").cookie(keeper)).andExpect(status().isOk());
		// Reading names is all: adding people still needs the Staff page.
		mvc.perform(post("/api/v1/staff").cookie(keeper)
				.contentType(MediaType.APPLICATION_JSON).content("{\"firstName\":\"A\",\"lastName\":\"B\",\"jobTitle\":\"Nurse\",\"category\":\"Clinical\"}"))
				.andExpect(status().isForbidden());
	}
	@Test
	void timeClockManagerWithoutOwnClockStillOpensTheManagerPages() throws Exception {
		Cookie manager = memberSession(org, "MEMBER");
		setRolePages("MEMBER", "tcadmin");
		mvc.perform(get("/api/v1/timeclock/settings").cookie(manager)).andExpect(status().isOk());
		mvc.perform(get("/api/v1/timeclock/members").cookie(manager)).andExpect(status().isOk());
		mvc.perform(get("/api/v1/timeclock/pto?scope=team").cookie(manager)).andExpect(status().isOk());
	}
}
