package com.crm.crm_backend.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.UUID;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.identity.application.Totp;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.domain.OrgRole;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.shared.security.SessionCookieService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Two-step sign-in: setup, the code step at login, backup codes, turning it off, and the owner's reset. */
@AutoConfigureMockMvc
class TwoStepSignInIntegrationTest extends BillingIntegrationTestBase {

	static final String PASSWORD = "secret-pass-1";

	@Autowired
	MockMvc mvc;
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

	UUID org;

	record Person(UUID id, String email) {
	}

	@BeforeEach
	void setUp() {
		org = practice(1).getId();
	}

	private Person person(OrgRole role) {
		User u = new User();
		u.setEmail(role.name().toLowerCase() + "-" + UUID.randomUUID() + "@example.test");
		u.setPasswordHash(encoder.encode(PASSWORD));
		u.setFullName(role.name() + " Person");
		u.setEmailVerified(true);
		u = users.saveAndFlush(u);
		Membership m = new Membership();
		m.setUserId(u.getId());
		m.setOrganizationId(org);
		m.setRole(role);
		memberships.saveAndFlush(m);
		return new Person(u.getId(), u.getEmail());
	}

	private MvcResult loginRaw(Person who) throws Exception {
		return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + who.email() + "\",\"password\":\"" + PASSWORD + "\"}")).andExpect(status().isOk()).andReturn();
	}

	private Cookie login(Person who) throws Exception {
		return loginRaw(who).getResponse().getCookie(SessionCookieService.COOKIE_NAME);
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
		String text = send(who, req, body).andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString();
		return text.isEmpty() ? null : json.readTree(text);
	}

	private static long nowStep() {
		return Totp.step(Instant.now().getEpochSecond());
	}

	/** Turns two-step on for the person and returns [secret, backup codes...]. */
	private String[] turnOn(Cookie me) throws Exception {
		JsonNode setup = ok(me, post("/api/v1/me/account/two-step/setup"), null);
		String secret = setup.get("secret").asText();
		assertThat(setup.get("otpauthUrl").asText()).startsWith("otpauth://totp/Utessa%3A").contains("issuer=Utessa");
		JsonNode codes = ok(me, post("/api/v1/me/account/two-step/enable"), "{\"code\":\"" + Totp.code(secret, nowStep()) + "\"}").get("codes");
		String[] out = new String[codes.size() + 1];
		out[0] = secret;
		for (int i = 0; i < codes.size(); i++) {
			out[i + 1] = codes.get(i).asText();
		}
		return out;
	}

	@Test
	void codesMatchTheRfc6238TestVectors() {
		// RFC 6238 appendix B, SHA-1 key "12345678901234567890" (6-digit form of the 8-digit values)
		String key = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";
		assertThat(Totp.code(key, Totp.step(59))).isEqualTo("287082");
		assertThat(Totp.code(key, Totp.step(1111111109))).isEqualTo("081804");
		assertThat(Totp.code(key, Totp.step(1234567890))).isEqualTo("005924");
		assertThat(Totp.code(key, Totp.step(2000000000))).isEqualTo("279037");
		// A code that was used can't be used again
		long s = Totp.step(1111111109);
		assertThat(Totp.match(key, "081804", s, -1)).isEqualTo(s);
		assertThat(Totp.match(key, "081804", s, s)).isEqualTo(-1);
	}

	@Test
	void setupThenTheCodeStepAtSignIn() throws Exception {
		Person me = person(OrgRole.FRONT);
		Cookie session = login(me);

		// Setup needs a right code before it turns on
		ok(session, post("/api/v1/me/account/two-step/setup"), null);
		send(session, post("/api/v1/me/account/two-step/enable"), "{\"code\":\"000000\"}").andExpect(status().isBadRequest());
		assertThat(ok(session, get("/api/v1/me/account"), null).get("twoStep").get("enabled").asBoolean()).isFalse();

		String[] on = turnOn(session);
		String secret = on[0];
		assertThat(on).hasSize(11);
		JsonNode status = ok(session, get("/api/v1/me/account"), null).get("twoStep");
		assertThat(status.get("enabled").asBoolean()).isTrue();
		assertThat(status.get("backupCodesLeft").asInt()).isEqualTo(10);
		assertThat(jdbc.queryForObject("SELECT totp_secret_enc FROM users WHERE id = ?", String.class, me.id())).doesNotContain(secret.replace(" ", ""));

		// The password alone no longer signs in
		MvcResult first = loginRaw(me);
		assertThat(first.getResponse().getCookie(SessionCookieService.COOKIE_NAME)).isNull();
		JsonNode step = json.readTree(first.getResponse().getContentAsString());
		assertThat(step.get("twoStepRequired").asBoolean()).isTrue();
		String ticket = step.get("ticket").asText();

		send(null, post("/api/v1/auth/login/two-step"), "{\"ticket\":\"" + ticket + "\",\"code\":\"123456\"}").andExpect(status().isBadRequest());
		// The code used during setup can't be replayed; the next one works
		MvcResult done = send(null, post("/api/v1/auth/login/two-step"),
				"{\"ticket\":\"" + ticket + "\",\"code\":\"" + Totp.code(secret, nowStep() + 1) + "\"}").andExpect(status().isOk()).andReturn();
		Cookie fresh = done.getResponse().getCookie(SessionCookieService.COOKIE_NAME);
		send(fresh, get("/api/v1/auth/me"), null).andExpect(status().isOk());
		// A ticket works once
		send(null, post("/api/v1/auth/login/two-step"), "{\"ticket\":\"" + ticket + "\",\"code\":\"" + Totp.code(secret, nowStep() + 1) + "\"}")
				.andExpect(status().isUnauthorized());

		JsonNode signIns = ok(fresh, get("/api/v1/me/account/security"), null).get("signIns");
		assertThat(signIns.get(0).get("success").asBoolean()).isTrue();
		assertThat(signIns.get(1).get("reason").asText()).isEqualTo("Wrong two-step code");
	}

	@Test
	void backupCodesWorkOnceAndFiveWrongCodesEndTheTicket() throws Exception {
		Person me = person(OrgRole.FRONT);
		String[] on = turnOn(login(me));
		String backup = on[3];

		String ticket = json.readTree(loginRaw(me).getResponse().getContentAsString()).get("ticket").asText();
		// Typed in capitals with a space: still accepted
		send(null, post("/api/v1/auth/login/two-step"), "{\"ticket\":\"" + ticket + "\",\"code\":\" " + backup.toUpperCase() + "\"}")
				.andExpect(status().isOk());

		ticket = json.readTree(loginRaw(me).getResponse().getContentAsString()).get("ticket").asText();
		send(null, post("/api/v1/auth/login/two-step"), "{\"ticket\":\"" + ticket + "\",\"code\":\"" + backup + "\"}").andExpect(status().isBadRequest());
		for (int i = 0; i < 3; i++) {
			send(null, post("/api/v1/auth/login/two-step"), "{\"ticket\":\"" + ticket + "\",\"code\":\"111111\"}").andExpect(status().isBadRequest());
		}
		// Fifth wrong try ends it; even a right code then needs a new sign-in
		send(null, post("/api/v1/auth/login/two-step"), "{\"ticket\":\"" + ticket + "\",\"code\":\"111111\"}").andExpect(status().isUnauthorized());
		send(null, post("/api/v1/auth/login/two-step"), "{\"ticket\":\"" + ticket + "\",\"code\":\"" + on[4] + "\"}").andExpect(status().isUnauthorized());
	}

	@Test
	void turningOffAndNewBackupCodesNeedThePassword() throws Exception {
		Person me = person(OrgRole.FRONT);
		Cookie session = login(me);
		String[] on = turnOn(session);

		send(session, post("/api/v1/me/account/two-step/backup-codes"), "{\"password\":\"nope\"}").andExpect(status().isBadRequest());
		JsonNode fresh = ok(session, post("/api/v1/me/account/two-step/backup-codes"), "{\"password\":\"" + PASSWORD + "\"}").get("codes");
		assertThat(fresh).hasSize(10);
		// Old codes stop working
		String ticket = json.readTree(loginRaw(me).getResponse().getContentAsString()).get("ticket").asText();
		send(null, post("/api/v1/auth/login/two-step"), "{\"ticket\":\"" + ticket + "\",\"code\":\"" + on[1] + "\"}").andExpect(status().isBadRequest());
		send(null, post("/api/v1/auth/login/two-step"), "{\"ticket\":\"" + ticket + "\",\"code\":\"" + fresh.get(0).asText() + "\"}").andExpect(status().isOk());

		send(session, post("/api/v1/me/account/two-step/disable"), "{\"password\":\"nope\"}").andExpect(status().isBadRequest());
		JsonNode acc = ok(session, post("/api/v1/me/account/two-step/disable"), "{\"password\":\"" + PASSWORD + "\"}");
		assertThat(acc.get("twoStep").get("enabled").asBoolean()).isFalse();
		assertThat(loginRaw(me).getResponse().getCookie(SessionCookieService.COOKIE_NAME)).isNotNull();
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM access_audit WHERE subject_user_id = ? AND action IN ('TWO_STEP_ON','TWO_STEP_OFF','BACKUP_CODES_RENEWED')",
				Integer.class, me.id())).isEqualTo(3);
	}

	@Test
	void ownerCanResetSomeonesTwoStepButAnAdminCannotResetTheOwner() throws Exception {
		Person owner = person(OrgRole.OWNER);
		Person admin = person(OrgRole.ADMIN);
		Person staff = person(OrgRole.FRONT);
		Cookie ownerSession = login(owner);
		turnOn(ownerSession);
		Cookie adminSession = login(admin);
		turnOn(login(staff));

		boolean shown = false;
		for (JsonNode m : ok(adminSession, get("/api/v1/team"), null).get("members")) {
			if (m.get("userId").asText().equals(staff.id().toString())) {
				shown = m.get("twoStepOn").asBoolean();
			}
		}
		assertThat(shown).isTrue();

		send(adminSession, post("/api/v1/team/members/" + owner.id() + "/two-step/reset"), null).andExpect(status().isForbidden());
		send(adminSession, post("/api/v1/team/members/" + staff.id() + "/two-step/reset"), null).andExpect(status().isNoContent());
		// Staff signs in with the password only now
		assertThat(loginRaw(staff).getResponse().getCookie(SessionCookieService.COOKIE_NAME)).isNotNull();
		send(adminSession, post("/api/v1/team/members/" + staff.id() + "/two-step/reset"), null).andExpect(status().isBadRequest());
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM access_audit WHERE subject_user_id = ? AND action = 'TWO_STEP_RESET'",
				Integer.class, staff.id())).isEqualTo(1);
		// A FRONT role can't reset anyone
		Cookie otherStaff = login(person(OrgRole.FRONT));
		send(otherStaff, post("/api/v1/team/members/" + admin.id() + "/two-step/reset"), null).andExpect(status().isForbidden());
	}

	@Test
	void practiceCanRequireTwoStepAndPeopleWithoutItCanOnlySetItUp() throws Exception {
		Person owner = person(OrgRole.OWNER);
		Person staff = person(OrgRole.FRONT);
		Cookie ownerSession = login(owner);
		Cookie staffSession = login(staff);

		// The owner must use it before requiring it
		send(ownerSession, put("/api/v1/team/security"), "{\"requireTwoStep\":true}").andExpect(status().isBadRequest());
		turnOn(ownerSession);
		JsonNode sec = ok(ownerSession, put("/api/v1/team/security"), "{\"requireTwoStep\":true}");
		assertThat(sec.get("requireTwoStep").asBoolean()).isTrue();
		assertThat(sec.get("membersWithTwoStep").asInt()).isEqualTo(1);
		assertThat(sec.get("members").asInt()).isEqualTo(2);
		// Staff can't use the app now, only see who they are and set it up
		send(staffSession, get("/api/v1/team"), null).andExpect(status().isForbidden());
		send(staffSession, get("/api/v1/me/profile"), null).andExpect(status().isForbidden());
		assertThat(ok(staffSession, get("/api/v1/auth/me"), null).get("twoStepSetupRequired").asBoolean()).isTrue();
		assertThat(ok(ownerSession, get("/api/v1/auth/me"), null).get("twoStepSetupRequired").asBoolean()).isFalse();
		send(ownerSession, get("/api/v1/team"), null).andExpect(status().isOk());

		turnOn(staffSession);
		assertThat(ok(staffSession, get("/api/v1/auth/me"), null).get("twoStepSetupRequired").asBoolean()).isFalse();
		send(staffSession, get("/api/v1/me/profile"), null).andExpect(status().isOk());
		// While required, people can't turn it off for themselves
		send(staffSession, post("/api/v1/me/account/two-step/disable"), "{\"password\":\"" + PASSWORD + "\"}").andExpect(status().isForbidden());

		// After an owner reset (lost phone), the person has to set it up again before using the app
		send(ownerSession, post("/api/v1/team/members/" + staff.id() + "/two-step/reset"), null).andExpect(status().isNoContent());
		send(staffSession, get("/api/v1/me/profile"), null).andExpect(status().isForbidden());

		// Optional again: everyone gets back in
		assertThat(ok(ownerSession, put("/api/v1/team/security"), "{\"requireTwoStep\":false}").get("requireTwoStep").asBoolean()).isFalse();
		send(staffSession, get("/api/v1/me/profile"), null).andExpect(status().isOk());
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM access_audit WHERE organization_id = ? AND action IN ('TWO_STEP_REQUIRED','TWO_STEP_NOT_REQUIRED')",
				Integer.class, org)).isEqualTo(2);
		// A role without team access can't change it
		send(staffSession, put("/api/v1/team/security"), "{\"requireTwoStep\":true}").andExpect(status().isForbidden());
	}
}
