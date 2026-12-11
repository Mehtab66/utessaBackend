package com.crm.crm_backend.calendar;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.calendar.application.GoogleClient;
import com.crm.crm_backend.calendar.infrastructure.CalAuditRepository;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.crm.application.TokenCipher;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.domain.OrgRole;
import com.crm.crm_backend.shared.security.SessionCookieService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

/**
 * Shared set-up for the Google Calendar tests: Google itself is mocked ({@link GoogleClient}); everything else
 * is the real app and database. Gives test people, and runs the connect popup flow for them.
 */
@AutoConfigureMockMvc
@TestPropertySource(properties = {
		"google.enabled=true",
		"google.client-id=test-client.apps.googleusercontent.com",
		"google.client-secret=test-secret"
})
abstract class GoogleCalendarTestBase extends BillingIntegrationTestBase {

	@Autowired
	MockMvc mvc;
	@Autowired
	ObjectMapper json;
	@Autowired
	TokenCipher cipher;
	@Autowired
	CalConnectionRepository connections;
	@Autowired
	CalAuditRepository audit;
	@MockitoBean
	GoogleClient google;

	record Person(UUID userId, String email, Cookie cookie) {
	}

	UUID org;
	Person owner;

	@BeforeEach
	void setUp() {
		reset(google);
		org = practice(1).getId();
		owner = person(org, "OWNER");
	}

	protected Person person(UUID orgId, String role) {
		User u = new User();
		u.setEmail(role.toLowerCase() + "-" + UUID.randomUUID() + "@example.test");
		u.setPasswordHash("x");
		u.setFullName(role + " Tester");
		u.setEmailVerified(true);
		u = userRepository.saveAndFlush(u);
		Membership m = new Membership();
		m.setUserId(u.getId());
		m.setOrganizationId(orgId);
		m.setRole(OrgRole.valueOf(role));
		membershipRepository.saveAndFlush(m);
		String token = jwtService.generateToken(u.getId(), orgId, u.getEmail(), role, true, false);
		return new Person(u.getId(), u.getEmail(), new Cookie(SessionCookieService.COOKIE_NAME, token));
	}

	protected JsonNode getJson(Person who, String url) throws Exception {
		return json.readTree(mvc.perform(get(url).cookie(who.cookie())).andExpect(status().isOk())
				.andReturn().getResponse().getContentAsString());
	}

	protected static String idToken(Map<String, Object> claims) throws Exception {
		Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
		String body = b64.encodeToString(new ObjectMapper().writeValueAsBytes(claims));
		return b64.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8)) + "." + body + ".sig";
	}

	protected JsonNode tokenResponse(String scope, String email, String hd, String sub) throws Exception {
		Map<String, Object> claims = new java.util.HashMap<>(Map.of("sub", sub, "email", email, "name", "Dana Doctor"));
		if (hd != null) {
			claims.put("hd", hd);
		}
		return json.readTree(json.writeValueAsString(Map.of(
				"access_token", "ya29.access-" + sub,
				"refresh_token", "1//refresh-" + sub,
				"expires_in", 3599,
				"scope", scope,
				"id_token", idToken(claims))));
	}

	protected static final String ALL_SCOPES = String.join(" ", "openid",
			"https://www.googleapis.com/auth/userinfo.email", GoogleClient.SCOPE_CALENDAR_LIST,
			GoogleClient.SCOPE_EVENTS, GoogleClient.SCOPE_FREEBUSY);

	protected JsonNode calendarList() throws Exception {
		return json.readTree("""
				{"items":[
				 {"id":"dana@practice.example","summary":"Dana","primary":true,"accessRole":"owner","backgroundColor":"#16a765","timeZone":"America/Chicago","selected":true},
				 {"id":"holidays@group.v.calendar.google.com","summary":"Holidays","accessRole":"reader","selected":false},
				 {"id":"team@group.calendar.google.com","summary":"Team","accessRole":"writer","selected":true}
				]}""");
	}

	/** Runs the whole popup flow for a person and returns the callback page. */
	protected String connect(Person who, String sub) throws Exception {
		when(google.exchangeCode("code-" + sub)).thenReturn(tokenResponse(ALL_SCOPES, "dana@practice.example", "practice.example", sub));
		when(google.calendarGet(eq("ya29.access-" + sub), anyString())).thenReturn(calendarList());
		when(google.authorizeUrl(anyString(), anyString())).thenReturn("https://accounts.google.com/o/oauth2/v2/auth?x");
		mvc.perform(get("/api/v1/calendar/google/oauth/url").cookie(who.cookie())).andExpect(status().isOk());
		ArgumentCaptor<String> state = ArgumentCaptor.forClass(String.class);
		verify(google, atLeastOnce()).authorizeUrl(state.capture(), eq(who.email()));
		// Public endpoint: no Utessa cookie in the popup.
		return mvc.perform(get("/api/v1/calendar/google/oauth/callback")
						.param("code", "code-" + sub).param("state", state.getValue()))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
	}
}
