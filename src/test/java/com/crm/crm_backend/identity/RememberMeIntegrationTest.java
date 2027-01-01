package com.crm.crm_backend.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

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
import com.crm.crm_backend.shared.security.SessionCookieService;

/** Remember me keeps the session cookie after the browser closes; otherwise it is a session cookie. */
@AutoConfigureMockMvc
class RememberMeIntegrationTest extends BillingIntegrationTestBase {

	static final String PASSWORD = "secret-pass-1";

	@Autowired
	MockMvc mvc;
	@Autowired
	UserRepository users;
	@Autowired
	MembershipRepository memberships;
	@Autowired
	PasswordEncoder encoder;

	UUID org;

	@BeforeEach
	void setUp() {
		org = practice(1).getId();
	}

	private User verifiedOwner() {
		User u = new User();
		u.setEmail("remember-" + UUID.randomUUID() + "@example.test");
		u.setPasswordHash(encoder.encode(PASSWORD));
		u.setFullName("Remember Owner");
		u.setEmailVerified(true);
		u = users.saveAndFlush(u);
		Membership m = new Membership();
		m.setUserId(u.getId());
		m.setOrganizationId(org);
		m.setRole(OrgRole.OWNER);
		memberships.saveAndFlush(m);
		return u;
	}

	private MvcResult login(String email, boolean rememberMe) throws Exception {
		return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\",\"rememberMe\":" + rememberMe + "}"))
				.andExpect(status().isOk())
				.andReturn();
	}

	@Test
	void rememberMeKeepsTheCookieAfterTheBrowserCloses() throws Exception {
		User user = verifiedOwner();
		String setCookie = login(user.getEmail(), true).getResponse().getHeader("Set-Cookie");
		assertThat(setCookie).contains(SessionCookieService.COOKIE_NAME);
		assertThat(setCookie).contains("Max-Age=86400");
	}

	@Test
	void withoutRememberMeTheCookieEndsWithTheBrowserSession() throws Exception {
		User user = verifiedOwner();
		String setCookie = login(user.getEmail(), false).getResponse().getHeader("Set-Cookie");
		assertThat(setCookie).contains(SessionCookieService.COOKIE_NAME);
		assertThat(setCookie).doesNotContain("Max-Age=");
	}
}
