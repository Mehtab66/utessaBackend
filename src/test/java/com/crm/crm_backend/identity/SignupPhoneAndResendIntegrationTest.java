package com.crm.crm_backend.identity;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;

/** Signup phone digits and the 60-second verification-code resend cooldown. */
@AutoConfigureMockMvc
class SignupPhoneAndResendIntegrationTest extends BillingIntegrationTestBase {

	@Autowired
	MockMvc mvc;
	@Autowired
	JdbcTemplate jdbc;

	private String signupBody(String email, String phone) {
		String phoneJson = phone == null ? "null" : "\"" + phone + "\"";
		return """
				{"fullName":"Pat Owner","email":"%s","password":"Secret-pass-1!","organizationName":"Phone Practice %s","teamSizeBand":5,"phone":%s,"termsAccepted":true}
				""".formatted(email, UUID.randomUUID(), phoneJson);
	}

	@Test
	void signupRejectsLettersInThePhoneNumber() throws Exception {
		String email = "phone-letters-" + UUID.randomUUID() + "@example.test";
		mvc.perform(post("/api/v1/auth/signup").contentType(MediaType.APPLICATION_JSON)
				.content(signupBody(email, "555ABC1234")))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.message").value("Phone number can only contain digits."));
	}

	@Test
	void signupRejectsAMissingPhoneNumber() throws Exception {
		String email = "phone-missing-" + UUID.randomUUID() + "@example.test";
		mvc.perform(post("/api/v1/auth/signup").contentType(MediaType.APPLICATION_JSON)
				.content(signupBody(email, null)))
				.andExpect(status().isBadRequest());
	}

	@Test
	void signupAcceptsADigitsOnlyPhoneNumber() throws Exception {
		String email = "phone-digits-" + UUID.randomUUID() + "@example.test";
		mvc.perform(post("/api/v1/auth/signup").contentType(MediaType.APPLICATION_JSON)
				.content(signupBody(email, "5551234567")))
				.andExpect(status().isCreated());
	}

	@Test
	void resendIsBlockedUntilTheCooldownExpires() throws Exception {
		String email = "resend-" + UUID.randomUUID() + "@example.test";
		mvc.perform(post("/api/v1/auth/signup").contentType(MediaType.APPLICATION_JSON)
				.content(signupBody(email, "5551234567")))
				.andExpect(status().isCreated());

		mvc.perform(post("/api/v1/auth/resend-code").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\"}"))
				.andExpect(status().isTooManyRequests())
				.andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("Please wait")));

		jdbc.update("UPDATE email_verifications SET created_at = ? WHERE lower(email) = ?",
				Timestamp.from(Instant.now().minusSeconds(61)), email);

		mvc.perform(post("/api/v1/auth/resend-code").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\"}"))
				.andExpect(status().isNoContent());

		mvc.perform(post("/api/v1/auth/resend-code").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\"}"))
				.andExpect(status().isTooManyRequests());
	}
}
