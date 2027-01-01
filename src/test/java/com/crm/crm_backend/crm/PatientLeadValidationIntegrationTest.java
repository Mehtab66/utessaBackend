package com.crm.crm_backend.crm;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;

import jakarta.servlet.http.Cookie;

/** Patient leads need a valid first name. Last name is optional for a single legal name. */
@AutoConfigureMockMvc
class PatientLeadValidationIntegrationTest extends BillingIntegrationTestBase {

	@Autowired
	MockMvc mvc;

	Cookie owner;

	@BeforeEach
	void setUp() {
		UUID org = practice(1).getId();
		owner = memberSession(org, "OWNER");
	}

	@Test
	void createAcceptsASingleLegalName() throws Exception {
		mvc.perform(post("/api/v1/crm/patients").cookie(owner).contentType(MediaType.APPLICATION_JSON)
				.content("{\"firstName\":\"Madonna\",\"phone\":\"5551234567\"}"))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.firstName").value("Madonna"));
	}

	@Test
	void createRejectsDigitsAndSymbolsInTheFirstName() throws Exception {
		mvc.perform(post("/api/v1/crm/patients").cookie(owner).contentType(MediaType.APPLICATION_JSON)
				.content("{\"firstName\":\"Ada1\",\"lastName\":\"Lovelace\",\"phone\":\"5551234567\"}"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.message").value("First name can include letters, spaces, hyphens, apostrophes, and periods."));
	}

	@Test
	void createAcceptsUnicodeNamesAndNormalizesSpaces() throws Exception {
		mvc.perform(post("/api/v1/crm/patients").cookie(owner).contentType(MediaType.APPLICATION_JSON)
				.content("{\"firstName\":\"  José  \",\"lastName\":\"  de   Silva \",\"phone\":\"5551234567\"}"))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.firstName").value("José"))
				.andExpect(jsonPath("$.lastName").value("de Silva"));
	}

	@Test
	void createAcceptsALeadWithFirstNameLastNameAndPhone() throws Exception {
		mvc.perform(post("/api/v1/crm/patients").cookie(owner).contentType(MediaType.APPLICATION_JSON)
				.content("{\"firstName\":\"Ada\",\"lastName\":\"Lovelace\",\"phone\":\"5551234567\"}"))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.firstName").value("Ada"))
				.andExpect(jsonPath("$.lastName").value("Lovelace"));
	}
}
