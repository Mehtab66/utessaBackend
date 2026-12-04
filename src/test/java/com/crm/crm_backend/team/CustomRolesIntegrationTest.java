package com.crm.crm_backend.team;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.domain.OrgRole;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

/** Roles a practice adds in Customize roles: in the one role list, given to people, enforced, deleted with a move. */
@AutoConfigureMockMvc
class CustomRolesIntegrationTest extends BillingIntegrationTestBase {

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

	private ResultActions send(Cookie who, MockHttpServletRequestBuilder req, Object body) throws Exception {
		req.cookie(who);
		if (body != null) {
			req.contentType(MediaType.APPLICATION_JSON).content(body instanceof String s ? s : json.writeValueAsString(body));
		}
		return mvc.perform(req);
	}

	private JsonNode roles() throws Exception {
		return json.readTree(send(owner, get("/api/v1/team/roles"), null).andExpect(status().isOk()).andReturn()
				.getResponse().getContentAsString());
	}

	/** The current list as Customize roles would send it back, with changes applied by the caller. */
	private List<Map<String, Object>> layout(JsonNode settings) {
		List<Map<String, Object>> out = new ArrayList<>();
		for (JsonNode r : settings.get("roles")) {
			Map<String, Object> m = new java.util.HashMap<>();
			m.put("key", r.get("role").asText());
			m.put("name", r.get("label").asText());
			m.put("description", r.get("description").isNull() ? null : r.get("description").asText());
			m.put("icon", r.get("icon").asText());
			m.put("hidden", r.get("hidden").asBoolean());
			out.add(m);
		}
		return out;
	}

	private JsonNode byName(JsonNode settings, String name) {
		for (JsonNode r : settings.get("roles")) {
			if (r.get("label").asText().equals(name)) {
				return r;
			}
		}
		return null;
	}

	@Test
	void addedRoleSitsInTheListAndControlsAccess() throws Exception {
		Cookie member = memberSession(org, "MEMBER");
		UUID memberId = membershipRepository.findByOrganizationId(org).stream()
				.filter(m -> m.getRole() == OrgRole.MEMBER).map(Membership::getUserId).findFirst().orElseThrow();

		// Add "Scheduler" right after Front desk, starting with Front desk's pages, and rename Billing.
		List<Map<String, Object>> list = layout(roles());
		int front = 0;
		for (int i = 0; i < list.size(); i++) {
			if ("FRONT".equals(list.get(i).get("key"))) {
				front = i;
			}
			if ("BILLING".equals(list.get(i).get("key"))) {
				list.get(i).put("name", "Billing team");
			}
		}
		Map<String, Object> added = new java.util.HashMap<>();
		added.put("name", "Scheduler");
		added.put("description", "Books visits.");
		added.put("icon", "calendar");
		added.put("copyFrom", "FRONT");
		list.add(front + 1, added);
		JsonNode s = json.readTree(send(owner, put("/api/v1/team/roles/layout"), Map.of("roles", list, "deleted", List.of()))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
		assertThat(s.get("roles").size()).isEqualTo(11);
		assertThat(s.get("roles").get(front + 1).get("label").asText()).isEqualTo("Scheduler");
		JsonNode scheduler = byName(s, "Scheduler");
		assertThat(scheduler.get("builtIn").asBoolean()).isFalse();
		assertThat(scheduler.get("icon").asText()).isEqualTo("calendar");
		assertThat(scheduler.get("permissions").toString()).contains("patients", "appointments");
		assertThat(byName(s, "Billing team")).isNotNull();
		String key = scheduler.get("role").asText();

		// Give it to a person: their access follows the added role at once.
		send(member, get("/api/v1/crm/patients"), null).andExpect(status().isForbidden());
		send(owner, put("/api/v1/team/members/" + memberId), Map.of("role", key)).andExpect(status().isOk());
		send(member, get("/api/v1/crm/patients"), null).andExpect(status().isOk());
		JsonNode me = json.readTree(send(member, get("/api/v1/auth/me"), null).andReturn().getResponse().getContentAsString());
		assertThat(me.get("roleKey").asText()).isEqualTo(key);
		assertThat(me.get("roleName").asText()).isEqualTo("Scheduler");
		assertThat(me.get("role").asText()).isEqualTo("MEMBER");

		// Other pages that list people show the added role's name too.
		for (String url : List.of("/api/v1/workspace/team", "/api/v1/crm/team", "/api/v1/timeclock/team/now")) {
			String body = send(owner, get(url), null).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
			assertThat(body).as(url).contains("\"roleName\":\"Scheduler\"");
		}

		// Narrow its pages; never owner/admin rights.
		send(owner, put("/api/v1/team/roles/" + key), "{\"permissions\":[\"timeclock\"]}").andExpect(status().isOk());
		send(member, get("/api/v1/crm/patients"), null).andExpect(status().isForbidden());
		send(owner, put("/api/v1/team/roles/" + key), "{\"permissions\":[\"team\"]}").andExpect(status().isBadRequest());
		send(member, get("/api/v1/team"), null).andExpect(status().isForbidden());

		// Can't hide a role people still use.
		List<Map<String, Object>> hide = layout(roles());
		hide.stream().filter(m -> key.equals(m.get("key"))).forEach(m -> m.put("hidden", true));
		send(owner, put("/api/v1/team/roles/layout"), Map.of("roles", hide, "deleted", List.of())).andExpect(status().isBadRequest());

		// Delete it, moving its person to Front desk.
		List<Map<String, Object>> rest = layout(roles());
		rest.removeIf(m -> key.equals(m.get("key")));
		send(owner, put("/api/v1/team/roles/layout"),
				Map.of("roles", rest, "deleted", List.of(Map.of("key", key, "moveTo", "FRONT")))).andExpect(status().isOk());
		Membership after = membershipRepository.findByUserIdAndOrganizationId(memberId, org).orElseThrow();
		assertThat(after.getRole()).isEqualTo(OrgRole.FRONT);
		assertThat(after.getCustomRoleId()).isNull();
		send(member, get("/api/v1/crm/patients"), null).andExpect(status().isOk());
		assertThat(roles().get("roles").size()).isEqualTo(10);

		// Reset brings built-in names back.
		send(owner, delete("/api/v1/team/roles/layout"), null).andExpect(status().isOk());
		assertThat(byName(roles(), "Billing")).isNotNull();
	}

	@Test
	void layoutRules() throws Exception {
		List<Map<String, Object>> list = layout(roles());
		// Duplicate names
		list.get(2).put("name", list.get(3).get("name"));
		send(owner, put("/api/v1/team/roles/layout"), Map.of("roles", list, "deleted", List.of())).andExpect(status().isBadRequest());
		// Owner can't be hidden; built-in can't be deleted
		List<Map<String, Object>> l2 = layout(roles());
		l2.stream().filter(m -> "OWNER".equals(m.get("key"))).forEach(m -> m.put("hidden", true));
		send(owner, put("/api/v1/team/roles/layout"), Map.of("roles", l2, "deleted", List.of())).andExpect(status().isBadRequest());
		send(owner, put("/api/v1/team/roles/layout"),
				Map.of("roles", layout(roles()), "deleted", List.of(Map.of("key", "HR", "moveTo", "MEMBER")))).andExpect(status().isBadRequest());
		// Hidden role can't be given out
		List<Map<String, Object>> l3 = layout(roles());
		l3.stream().filter(m -> "OUTREACH".equals(m.get("key"))).forEach(m -> m.put("hidden", true));
		send(owner, put("/api/v1/team/roles/layout"), Map.of("roles", l3, "deleted", List.of())).andExpect(status().isOk());
		send(owner, post("/api/v1/team/invites"),
				Map.of("email", "x-" + UUID.randomUUID() + "@example.test", "role", "OUTREACH")).andExpect(status().isBadRequest());
		// Only owner/admin
		send(memberSession(org, "MANAGER"), put("/api/v1/team/roles/layout"), Map.of("roles", layout(roles()), "deleted", List.of()))
				.andExpect(status().isForbidden());
	}
}
