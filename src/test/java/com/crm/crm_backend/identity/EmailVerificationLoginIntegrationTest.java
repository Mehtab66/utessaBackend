package com.crm.crm_backend.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.domain.OrgRole;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.shared.security.JwtService;
import com.crm.crm_backend.shared.security.SessionCookieService;

/** Unverified accounts cannot sign in or keep using a session until the email is verified. */
@AutoConfigureMockMvc
class EmailVerificationLoginIntegrationTest extends BillingIntegrationTestBase {

	static final String PASSWORD = "secret-pass-1";
	static final String VERIFY_MESSAGE = "Please verify your email address before signing in.";

	@Autowired
	MockMvc mvc;
	@Autowired
	UserRepository users;
	@Autowired
	MembershipRepository memberships;
	@Autowired
	PasswordEncoder encoder;
	@Autowired
	JwtService jwtService;

	UUID org;

	@BeforeEach
	void setUp() {
		org = practice(1).getId();
	}

	private User unverifiedOwner() {
		User u = new User();
		u.setEmail("unverified-" + UUID.randomUUID() + "@example.test");
		u.setPasswordHash(encoder.encode(PASSWORD));
		u.setFullName("Unverified Owner");
		u.setEmailVerified(false);
		u = users.saveAndFlush(u);
		Membership m = new Membership();
		m.setUserId(u.getId());
		m.setOrganizationId(org);
		m.setRole(OrgRole.OWNER);
		memberships.saveAndFlush(m);
		return u;
	}

	private MvcResult login(String email, String password) throws Exception {
		return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}")).andReturn();
	}

	@Test
	void unverifiedAccountCannotSignIn() throws Exception {
		User user = unverifiedOwner();

		mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + user.getEmail() + "\",\"password\":\"" + PASSWORD + "\"}"))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.message").value(VERIFY_MESSAGE))
				.andExpect(result -> assertThat(result.getResponse().getCookie(SessionCookieService.COOKIE_NAME)).isNull());
	}

	@Test
	void wrongPasswordStillHidesWhetherTheEmailIsUnverified() throws Exception {
		User user = unverifiedOwner();

		mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + user.getEmail() + "\",\"password\":\"wrong-password\"}"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.message").value("Invalid email or password."));
	}

	@Test
	void verifiedAccountCanSignIn() throws Exception {
		User user = unverifiedOwner();
		user.setEmailVerified(true);
		users.saveAndFlush(user);

		MvcResult result = login(user.getEmail(), PASSWORD);
		assertThat(result.getResponse().getStatus()).isEqualTo(200);
		assertThat(result.getResponse().getCookie(SessionCookieService.COOKIE_NAME)).isNotNull();
	}

	@Test
	void unverifiedSessionCannotOpenTheApp() throws Exception {
		User user = unverifiedOwner();
		String token = jwtService.generateToken(user.getId(), org, user.getEmail(), "OWNER", false, false);
		Cookie cookie = new Cookie(SessionCookieService.COOKIE_NAME, token);

		mvc.perform(get("/api/v1/auth/me").cookie(cookie))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.message").value(VERIFY_MESSAGE));
	}
}
