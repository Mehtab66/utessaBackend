package com.crm.crm_backend.organization;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.organization.domain.Organization;

/** The web address is only a label: whichever address a request comes from, the account decides the practice. */
@AutoConfigureMockMvc
class PracticeAddressIntegrationTest extends BillingIntegrationTestBase {

	@Autowired
	MockMvc mvc;

	@Test
	void theAccountDecidesThePracticeNotTheAddress() throws Exception {
		Organization mine = practice(1);
		Organization other = practice(1);
		mvc.perform(get("/api/v1/auth/me").cookie(memberSession(mine.getId(), "OWNER"))
						.header("Referer", "http://" + other.getSlug() + ".utessa.localhost:5173/app"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.organizationId").value(mine.getId().toString()))
				.andExpect(jsonPath("$.organizationSlug").value(mine.getSlug()));
	}
}
