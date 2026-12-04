package com.crm.crm_backend.tablelayout;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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

import jakarta.servlet.http.Cookie;

/** One set of table columns per practice: owner/admin change it, everyone who opens the table sees it. */
@AutoConfigureMockMvc
class TableLayoutIntegrationTest extends BillingIntegrationTestBase {

	@Autowired
	MockMvc mvc;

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

	@Test
	void ownerSetsColumnsAndEveryoneSeesThem() throws Exception {
		Cookie hr = memberSession(org, "HR");
		send(hr, get("/api/v1/table-layouts/providers"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.columns").doesNotExist()).andExpect(jsonPath("$.canEdit").value(false));

		send(owner, put("/api/v1/table-layouts/providers"), "{\"columns\":[\"name\",\"npi\",\"ready\",\"npi\"]}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.columns.length()").value(3)).andExpect(jsonPath("$.canEdit").value(true));
		send(hr, get("/api/v1/table-layouts/providers"), null).andExpect(jsonPath("$.columns[2]").value("ready"));

		// Only owner and admin change them
		send(hr, put("/api/v1/table-layouts/providers"), "{\"columns\":[\"name\"]}").andExpect(status().isForbidden());
		send(hr, delete("/api/v1/table-layouts/providers"), null).andExpect(status().isForbidden());
		send(memberSession(org, "ADMIN"), put("/api/v1/table-layouts/providers"), "{\"columns\":[\"name\"]}").andExpect(status().isOk());

		// One practice only
		send(memberSession(practice(1).getId(), "OWNER"), get("/api/v1/table-layouts/providers"), null)
				.andExpect(jsonPath("$.columns").doesNotExist());

		send(owner, delete("/api/v1/table-layouts/providers"), null).andExpect(status().isOk()).andExpect(jsonPath("$.columns").doesNotExist());
	}

	@Test
	void tableNeedsItsPagePermissionAndValidColumns() throws Exception {
		send(memberSession(org, "FRONT"), get("/api/v1/table-layouts/staff"), null).andExpect(status().isForbidden());
		send(owner, get("/api/v1/table-layouts/patients-secret"), null).andExpect(status().isNotFound());
		send(owner, put("/api/v1/table-layouts/staff"), "{\"columns\":[]}").andExpect(status().isBadRequest());
		send(owner, put("/api/v1/table-layouts/staff"), "{\"columns\":[\"<script>\"]}").andExpect(status().isBadRequest());
	}

	@Test
	void crmAndOperationsTablesFollowTheirPages() throws Exception {
		Cookie front = memberSession(org, "FRONT");
		send(owner, put("/api/v1/table-layouts/appointments"), "{\"columns\":[\"startsAt\",\"location\"]}").andExpect(status().isOk());
		// Front desk can open Appointments, so it sees the owner's columns but cannot change them
		send(front, get("/api/v1/table-layouts/appointments"), null)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.columns[1]").value("location"))
				.andExpect(jsonPath("$.canEdit").value(false));
		send(front, put("/api/v1/table-layouts/appointments"), "{\"columns\":[\"startsAt\"]}").andExpect(status().isForbidden());
		send(front, get("/api/v1/table-layouts/inventory-supplies"), null).andExpect(status().isOk());
		// Front desk has no Document vault page
		send(front, get("/api/v1/table-layouts/docvault"), null).andExpect(status().isForbidden());
		send(memberSession(org, "HR"), get("/api/v1/table-layouts/patient-leads"), null).andExpect(status().isForbidden());
	}

	@Test
	void eachTrackerHasItsOwnTableThatFollowsItsPage() throws Exception {
		String created = send(owner, post("/api/v1/operations/trackers"),
				"{\"scope\":\"STAFF\",\"name\":\"Badges\",\"fields\":[{\"id\":\"f1\",\"label\":\"Badge #\",\"type\":\"text\"}]}")
				.andExpect(status().is2xxSuccessful())
				.andReturn().getResponse().getContentAsString();
		String table = "/api/v1/table-layouts/tracker-" + com.jayway.jsonpath.JsonPath.read(created, "$.id");

		send(owner, put(table), "{\"columns\":[\"__person\",\"f1\"]}").andExpect(status().isOk());
		// A staff tracker needs the Staff page: HR has it, front desk does not
		send(memberSession(org, "HR"), get(table), null)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.columns[1]").value("f1"));
		send(memberSession(org, "FRONT"), get(table), null).andExpect(status().isForbidden());
		// Unknown or malformed trackers, and another practice's tracker, are not found
		send(owner, get("/api/v1/table-layouts/tracker-" + UUID.randomUUID()), null).andExpect(status().isNotFound());
		send(owner, get("/api/v1/table-layouts/tracker-abc"), null).andExpect(status().isNotFound());
		send(memberSession(practice(1).getId(), "OWNER"), get(table), null).andExpect(status().isNotFound());
	}

	@Test
	void timeClockPayrollFollowsTimeClockAdminAccess() throws Exception {
		// Only payroll keeps saved columns; the small time clock screens use their standard columns
		send(memberSession(org, "MEMBER"), get("/api/v1/table-layouts/tc-payroll"), null).andExpect(status().isForbidden());
		send(owner, put("/api/v1/table-layouts/tc-payroll"), "{\"columns\":[\"name\",\"email\"]}").andExpect(status().isOk());
		send(owner, get("/api/v1/table-layouts/tc-team-now"), null).andExpect(status().isNotFound());
		send(owner, get("/api/v1/table-layouts/tc-time-off"), null).andExpect(status().isNotFound());
	}

	@Test
	void platformTablesAreForSuperAdminsAndSharedAcrossThePlatform() throws Exception {
		Cookie superAdmin = superAdminSession();
		String table = "/api/v1/platform/table-layouts/platform-organizations";
		send(superAdmin, get(table), null).andExpect(status().isOk()).andExpect(jsonPath("$.canEdit").value(true));
		send(superAdmin, put(table), "{\"columns\":[\"name\",\"orgType\"]}").andExpect(status().isOk());
		// Another super admin sees the same columns
		send(superAdminSession(), get(table), null).andExpect(jsonPath("$.columns[1]").value("orgType"));
		// Practice owners can't read or change them, and unknown platform tables are not found
		send(owner, get(table), null).andExpect(status().isForbidden());
		send(owner, put(table), "{\"columns\":[\"name\"]}").andExpect(status().isForbidden());
		send(superAdmin, get("/api/v1/platform/table-layouts/providers"), null).andExpect(status().isNotFound());
		send(superAdmin, delete(table), null).andExpect(status().isOk()).andExpect(jsonPath("$.columns").doesNotExist());
	}

	private Cookie superAdminSession() {
		com.crm.crm_backend.identity.domain.User u = new com.crm.crm_backend.identity.domain.User();
		u.setEmail("super-" + UUID.randomUUID() + "@example.test");
		u.setPasswordHash("x");
		u.setFullName("Super Tester");
		u.setEmailVerified(true);
		u = userRepository.saveAndFlush(u);
		String token = jwtService.generateToken(u.getId(), null, u.getEmail(), null, true, true);
		return new Cookie(com.crm.crm_backend.shared.security.SessionCookieService.COOKIE_NAME, token);
	}
}
