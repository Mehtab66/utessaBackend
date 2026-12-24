package com.crm.crm_backend.organization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.crm.application.TokenCipher;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.organization.application.PracticeAddresses;
import com.crm.crm_backend.organization.domain.Organization;
import com.crm.crm_backend.team.application.InvitationMailer;

/** Outside connections and email links bring people back to their own practice's address. */
@AutoConfigureMockMvc
@TestPropertySource(properties = {"app.practice-url=http://*.utessa.localhost:5173", "billing.frontend-url=http://localhost:5173"})
class PracticeReturnIntegrationTest extends BillingIntegrationTestBase {

	private static final String[] CALLBACKS = {"/api/v1/calendar/google/oauth/callback", "/api/v1/calendar/microsoft/oauth/callback",
			"/api/v1/calendar/zoom/oauth/callback", "/api/v1/crm/ringcentral/oauth/callback"};

	@Autowired
	MockMvc mvc;
	@Autowired
	TokenCipher cipher;
	@Autowired
	PracticeAddresses addresses;
	@Autowired
	InvitationMailer mailer;

	@AfterEach
	void clear() {
		RequestContextHolder.resetRequestAttributes();
	}

	private static String address(Organization o) {
		return "http://" + o.getSlug() + ".utessa.localhost:5173";
	}

	private String page(String path, String state, String error) throws Exception {
		return mvc.perform(get(path).param("state", state).param("error", error)).andReturn().getResponse().getContentAsString();
	}

	@Test
	void everyConnectionAnswersThePracticeInTheSignedState() throws Exception {
		Organization o = practice(1);
		String ids = o.getId() + "|" + UUID.randomUUID() + "|";
		for (String path : CALLBACKS) {
			String state = cipher.sign((path.contains("ringcentral") ? "" : "x|") + ids + "9999999999|n");
			assertThat(page(path, state, "access_denied")).as(path).contains("\"" + address(o) + "\"").contains(address(o) + "/app");
		}
	}

	@Test
	void aForgedStateGetsOnlyTheMainAddressAndErrorTextCannotRunAsScript() throws Exception {
		Organization o = practice(1);
		for (String path : CALLBACKS) {
			assertThat(page(path, "x|" + o.getId() + ".bad", "</script><script>alert(1)</script>")).as(path)
					.doesNotContain(o.getSlug()).doesNotContain("<script>alert").contains("http://localhost:5173/app");
		}
	}

	@Test
	void emailLinksUseThePracticeAddressAndStaffWithoutAPracticeUseTheMainOne() {
		Organization o = practice(1);
		memberSession(o.getId(), "OWNER");
		UUID owner = membershipRepository.findByOrganizationId(o.getId()).get(0).getUserId();
		assertThat(mailer.linkFor(o.getId(), "abc")).isEqualTo(address(o) + "/invite/abc");
		assertThat(addresses.ofUser(owner)).isEqualTo(address(o));
		User staff = new User();
		staff.setEmail("staff-" + UUID.randomUUID() + "@example.test");
		staff.setPasswordHash("x");
		staff.setFullName("Platform Staff");
		staff = userRepository.saveAndFlush(staff);
		assertThat(addresses.ofUser(staff.getId())).isEqualTo("http://localhost:5173");
	}

	@Test
	void stripeReturnsToTheAddressThePersonIsWorkingOn() {
		Organization o = practice(1);
		assertThat(returnFrom(address(o), o)).isEqualTo(address(o));
		assertThat(returnFrom("http://localhost:5173", o)).isEqualTo("http://localhost:5173");
		assertThat(returnFrom("https://evil.test", o)).isEqualTo(address(o));
	}

	private String returnFrom(String origin, Organization o) {
		MockHttpServletRequest r = new MockHttpServletRequest();
		r.addHeader("Origin", origin);
		RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(r));
		return addresses.returnTo(o.getId());
	}
}
