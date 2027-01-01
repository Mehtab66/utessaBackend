package com.crm.crm_backend.operations;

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

/** Staff records reject invalid ZIP, phone, dates, FTE, hours and pay. */
@AutoConfigureMockMvc
class StaffValidationIntegrationTest extends BillingIntegrationTestBase {

	@Autowired
	MockMvc mvc;

	Cookie owner;

	@BeforeEach
	void setUp() {
		UUID org = practice(1).getId();
		owner = memberSession(org, "OWNER");
	}

	@Test
	void createRejectsInvalidHrValuesTogether() throws Exception {
		mvc.perform(post("/api/v1/staff").cookie(owner).contentType(MediaType.APPLICATION_JSON)
				.content("""
						{"firstName":"Pat","lastName":"Lee","jobTitle":"Reception","category":"Administrative",
						"zip":"12ab","mobilePhone":"abcdef","dateOfBirth":"2031-01-01","fte":"-5",
						"hoursPerWeek":"200","startDate":"1900-01-01","licenseExpiresOn":"2000-01-01","payRate":"-100"}
						"""))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.allOf(
						org.hamcrest.Matchers.containsString("ZIP"),
						org.hamcrest.Matchers.containsString("mobile phone"),
						org.hamcrest.Matchers.containsString("Date of birth cannot be in the future."),
						org.hamcrest.Matchers.containsString("FTE cannot be negative."),
						org.hamcrest.Matchers.containsString("Scheduled hours / week cannot be more than 80."),
						org.hamcrest.Matchers.containsString("Joining date must be in 1950 or later."),
						org.hamcrest.Matchers.containsString("Base pay / rate cannot be negative."))));
	}

	@Test
	void createAcceptsAValidStaffRecord() throws Exception {
		mvc.perform(post("/api/v1/staff").cookie(owner).contentType(MediaType.APPLICATION_JSON)
				.content("""
						{"firstName":"Pat","lastName":"Lee","jobTitle":"Reception","category":"Administrative",
						"zip":"75001","mobilePhone":"5551234567","dateOfBirth":"1990-05-01","fte":"1.0",
						"hoursPerWeek":"40","startDate":"2024-01-15","licenseExpiresOn":"2028-01-01","payRate":"18.50"}
						"""))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.firstName").value("Pat"));
	}
}
