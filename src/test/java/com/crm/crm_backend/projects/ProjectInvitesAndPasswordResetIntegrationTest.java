package com.crm.crm_backend.projects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.identity.application.PasswordResetService;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.domain.OrgRole;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.shared.security.JwtService;
import com.crm.crm_backend.shared.security.SessionCookieService;
import com.crm.crm_backend.team.application.InvitationMailer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

/** Inviting people to a project by email, and the forgot-password flow. */
@AutoConfigureMockMvc
class ProjectInvitesAndPasswordResetIntegrationTest extends BillingIntegrationTestBase {

	@Autowired
	MockMvc mvc;
	@Autowired
	JwtService jwt;
	@Autowired
	ObjectMapper json;
	@Autowired
	UserRepository users;
	@Autowired
	MembershipRepository memberships;
	@Autowired
	JdbcTemplate jdbc;
	@Autowired
	PasswordEncoder encoder;
	@MockitoBean
	InvitationMailer mailer;

	UUID org;
	Person owner;
	Person staff;

	record Person(UUID id, String email, Cookie session) {
	}

	@BeforeEach
	void setUp() {
		when(mailer.linkFor(any(), anyString())).thenAnswer(inv -> "http://localhost:5173/invite/" + inv.getArgument(1));
		org = practice(1).getId();
		owner = person(org, "OWNER", "secret-pass-1");
		staff = person(org, "FRONT", "secret-pass-1");
	}

	private Person person(UUID orgId, String role, String password) {
		User u = new User();
		u.setEmail(role.toLowerCase() + "-" + UUID.randomUUID() + "@example.test");
		u.setPasswordHash(encoder.encode(password));
		u.setFullName(role + " Person");
		u.setEmailVerified(true);
		u = users.saveAndFlush(u);
		Membership m = new Membership();
		m.setUserId(u.getId());
		m.setOrganizationId(orgId);
		m.setRole(OrgRole.valueOf(role));
		memberships.saveAndFlush(m);
		String token = jwt.generateToken(u.getId(), orgId, u.getEmail(), role, true, false);
		return new Person(u.getId(), u.getEmail(), new Cookie(SessionCookieService.COOKIE_NAME, token));
	}

	private ResultActions send(Cookie who, MockHttpServletRequestBuilder req, String body) throws Exception {
		if (who != null) {
			req.cookie(who);
		}
		if (body != null) {
			req.contentType(MediaType.APPLICATION_JSON).content(body);
		}
		return mvc.perform(req);
	}

	private JsonNode ok(Cookie who, MockHttpServletRequestBuilder req, String body) throws Exception {
		MvcResult r = send(who, req, body).andExpect(status().is2xxSuccessful()).andReturn();
		String text = r.getResponse().getContentAsString();
		return text.isEmpty() ? null : json.readTree(text);
	}

	private static String email() {
		return "new-" + UUID.randomUUID() + "@example.test";
	}

	@Test
	void projectInvitesAddPracticeMembersAndBringNewPeopleInOnAccept() throws Exception {
		String projectId = ok(owner.session(), post("/api/v1/projects"), "{\"name\":\"Open Westside\",\"visibility\":\"PRIVATE\"}")
				.get("project").get("id").asText();

		// Someone already in the practice is added straight away
		JsonNode added = ok(owner.session(), post("/api/v1/projects/" + projectId + "/invites"),
				"{\"email\":\"" + staff.email().toUpperCase() + "\",\"projectRole\":\"VIEWER\"}");
		assertThat(added.get("outcome").asText()).isEqualTo("ADDED");
		assertThat(added.get("members").findValuesAsText("userId")).contains(staff.id().toString());

		// A member who is not the project lead can't invite
		send(staff.session(), post("/api/v1/projects/" + projectId + "/invites"), "{\"email\":\"" + email() + "\"}")
				.andExpect(status().isForbidden());
		send(owner.session(), post("/api/v1/projects/" + projectId + "/invites"), "{\"email\":\"not-an-email\"}")
				.andExpect(status().isBadRequest());

		// Someone new gets a practice invite and waits on the project
		String newEmail = email();
		JsonNode invited = ok(owner.session(), post("/api/v1/projects/" + projectId + "/invites"),
				"{\"email\":\"" + newEmail + "\",\"fullName\":\"Nia New\",\"practiceRole\":\"FRONT\",\"projectRole\":\"EDITOR\"}");
		assertThat(invited.get("outcome").asText()).isEqualTo("INVITED");
		assertThat(invited.get("invites").get("canInviteNew").asBoolean()).isTrue();
		assertThat(invited.get("invites").get("invites")).hasSize(1);
		ArgumentCaptor<String> link = ArgumentCaptor.forClass(String.class);
		verify(mailer, atLeastOnce()).send(eq(newEmail), anyString(), anyString(), anyString(), link.capture());
		String token = link.getValue().substring(link.getValue().lastIndexOf('/') + 1);

		// Inviting the same email again does not send a second practice invite
		JsonNode again = ok(owner.session(), post("/api/v1/projects/" + projectId + "/invites"),
				"{\"email\":\"" + newEmail + "\",\"projectRole\":\"EDITOR\"}");
		assertThat(again.get("outcome").asText()).isEqualTo("INVITED");
		assertThat(again.get("invites").get("invites")).hasSize(1);

		// Accepting adds them to the private project as an editor
		MvcResult acc = send(null, post("/api/v1/invites/" + token + "/accept"), "{\"fullName\":\"Nia New\",\"password\":\"secret-pass-1\"}")
				.andExpect(status().isOk()).andReturn();
		Cookie nia = acc.getResponse().getCookie(SessionCookieService.COOKIE_NAME);
		JsonNode project = ok(nia, get("/api/v1/projects/" + projectId), null);
		assertThat(project.get("project").get("myRole").asText()).isEqualTo("EDITOR");
		assertThat(ok(owner.session(), get("/api/v1/projects/" + projectId + "/invites"), null).get("invites")).isEmpty();
		assertThat(ok(nia, get("/api/v1/projects/alerts"), null).get("items").findValuesAsText("title"))
				.anyMatch(t -> t.contains("Open Westside"));

		// Cancelling a waiting invite
		String other = email();
		JsonNode inv = ok(owner.session(), post("/api/v1/projects/" + projectId + "/invites"), "{\"email\":\"" + other + "\"}");
		String inviteId = inv.get("invites").get("invites").get(0).get("id").asText();
		assertThat(ok(owner.session(), delete("/api/v1/projects/" + projectId + "/invites/" + inviteId), null).get("invites")).isEmpty();
	}

	@Test
	void forgotPasswordResetsOnceAndSignsOutOldSessions() throws Exception {
		Cookie oldSession = owner.session();
		send(oldSession, get("/api/v1/auth/me"), null).andExpect(status().isOk());

		// Same answer whether or not the email has an account
		send(null, post("/api/v1/auth/forgot-password"), "{\"email\":\"nobody-" + UUID.randomUUID() + "@example.test\"}")
				.andExpect(status().isNoContent());
		send(null, post("/api/v1/auth/forgot-password"), "{\"email\":\"" + owner.email().toUpperCase() + "\"}")
				.andExpect(status().isNoContent());
		Integer rows = jdbc.queryForObject("SELECT COUNT(*) FROM password_reset_tokens WHERE user_id = ?", Integer.class, owner.id());
		assertThat(rows).isEqualTo(1);
		// At most three links an hour
		for (int i = 0; i < 4; i++) {
			send(null, post("/api/v1/auth/forgot-password"), "{\"email\":\"" + owner.email() + "\"}").andExpect(status().isNoContent());
		}
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM password_reset_tokens WHERE user_id = ?", Integer.class, owner.id())).isEqualTo(3);

		// The emailed link (only its hash is stored)
		String token = "test-token-" + UUID.randomUUID();
		jdbc.update("INSERT INTO password_reset_tokens (id, user_id, token_hash, expires_at) VALUES (?, ?, ?, ?)",
				UUID.randomUUID(), owner.id(), PasswordResetService.hash(token), Timestamp.from(Instant.now().plus(30, ChronoUnit.MINUTES)));
		send(null, post("/api/v1/auth/reset-password/check"), "{\"token\":\"" + token + "\"}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.email").value(containsString("*")));
		send(null, post("/api/v1/auth/reset-password/check"), "{\"token\":\"wrong\"}").andExpect(status().isBadRequest());
		send(null, post("/api/v1/auth/reset-password"), "{\"token\":\"" + token + "\",\"password\":\"short\"}")
				.andExpect(status().isBadRequest());

		Thread.sleep(1100); // the old session must be from an earlier second
		send(null, post("/api/v1/auth/reset-password"), "{\"token\":\"" + token + "\",\"password\":\"brand-new-pass\"}")
				.andExpect(status().isNoContent());

		// The link works once, the old session is signed out, and only the new password works
		send(null, post("/api/v1/auth/reset-password"), "{\"token\":\"" + token + "\",\"password\":\"another-pass-1\"}")
				.andExpect(status().isBadRequest());
		send(oldSession, get("/api/v1/auth/me"), null).andExpect(status().isUnauthorized());
		send(null, post("/api/v1/auth/login"), "{\"email\":\"" + owner.email() + "\",\"password\":\"secret-pass-1\"}")
				.andExpect(status().is4xxClientError());
		MvcResult login = send(null, post("/api/v1/auth/login"), "{\"email\":\"" + owner.email() + "\",\"password\":\"brand-new-pass\"}")
				.andExpect(status().isOk()).andReturn();
		Cookie fresh = login.getResponse().getCookie(SessionCookieService.COOKIE_NAME);
		send(fresh, get("/api/v1/auth/me"), null).andExpect(status().isOk());

		// An expired link does not work
		String expired = "expired-" + UUID.randomUUID();
		jdbc.update("INSERT INTO password_reset_tokens (id, user_id, token_hash, expires_at) VALUES (?, ?, ?, ?)",
				UUID.randomUUID(), owner.id(), PasswordResetService.hash(expired), Timestamp.from(Instant.now().minusSeconds(5)));
		send(null, post("/api/v1/auth/reset-password/check"), "{\"token\":\"" + expired + "\"}").andExpect(status().isBadRequest());
	}
}
