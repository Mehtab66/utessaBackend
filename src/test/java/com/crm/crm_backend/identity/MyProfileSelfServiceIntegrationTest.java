package com.crm.crm_backend.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.domain.OrgRole;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.shared.security.SessionCookieService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** My profile self-service: sessions, sign-in history, password change, own details, photo, equipment and bell settings. */
@AutoConfigureMockMvc
class MyProfileSelfServiceIntegrationTest extends BillingIntegrationTestBase {

	static final String PASSWORD = "secret-pass-1";
	static final String CHROME_WIN = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36";
	static final String SAFARI_IPHONE = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1";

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
	UUID userId;
	String email;

	@BeforeEach
	void setUp() {
		org = practice(1).getId();
		User u = new User();
		email = "self-" + UUID.randomUUID() + "@example.test";
		u.setEmail(email);
		u.setPasswordHash(encoder.encode(PASSWORD));
		u.setFullName("Sam Staff");
		u.setEmailVerified(true);
		u = users.saveAndFlush(u);
		userId = u.getId();
		Membership m = new Membership();
		m.setUserId(userId);
		m.setOrganizationId(org);
		m.setRole(OrgRole.FRONT);
		memberships.saveAndFlush(m);
	}

	private Cookie login(String userAgent) throws Exception {
		MvcResult r = mvc.perform(post("/api/v1/auth/login").header("User-Agent", userAgent)
				.contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
				.andExpect(status().isOk()).andReturn();
		return r.getResponse().getCookie(SessionCookieService.COOKIE_NAME);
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

	private UUID linkStaffRecord() {
		UUID id = UUID.randomUUID();
		jdbc.update("INSERT INTO staff_members (id, organization_id, first_name, last_name, job_title, category, user_id, mobile_phone) "
				+ "VALUES (?, ?, 'Sam', 'Staff', 'Front desk', 'Administrative', ?, '512-555-0100')", id, org, userId);
		return id;
	}

	@Test
	void sessionsListSignOutOneAndSignOutOthers() throws Exception {
		Cookie laptop = login(CHROME_WIN);
		Cookie phone = login(SAFARI_IPHONE);
		Cookie tablet = login(SAFARI_IPHONE);

		JsonNode sec = ok(laptop, get("/api/v1/me/account/security"), null);
		assertThat(sec.get("sessions")).hasSize(3);
		JsonNode first = sec.get("sessions").get(0);
		assertThat(first.get("current").asBoolean()).isTrue();
		assertThat(first.get("device").asText()).isEqualTo("Windows");
		assertThat(first.get("browser").asText()).isEqualTo("Chrome");
		assertThat(sec.get("signIns")).hasSize(3);

		// Sign out the phone from the laptop: the phone is refused on its next request
		String phoneId = null;
		for (JsonNode s : ok(phone, get("/api/v1/me/account/security"), null).get("sessions")) {
			if (s.get("current").asBoolean()) {
				phoneId = s.get("id").asText();
			}
		}
		send(laptop, delete("/api/v1/me/account/sessions/" + phoneId), null).andExpect(status().isNoContent());
		send(phone, get("/api/v1/auth/me"), null).andExpect(status().isUnauthorized());
		// Someone else's or an ended session can't be ended again
		send(laptop, delete("/api/v1/me/account/sessions/" + phoneId), null).andExpect(status().isNotFound());

		// Sign out everywhere else: the tablet is refused, the laptop keeps working
		JsonNode ended = ok(laptop, post("/api/v1/me/account/sessions/sign-out-others"), null);
		assertThat(ended.get("ended").asInt()).isEqualTo(1);
		send(tablet, get("/api/v1/auth/me"), null).andExpect(status().isUnauthorized());
		send(laptop, get("/api/v1/auth/me"), null).andExpect(status().isOk());
		assertThat(ok(laptop, get("/api/v1/me/account/security"), null).get("sessions")).hasSize(1);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM access_audit WHERE subject_user_id = ? AND action = 'SIGNED_OUT_OTHERS'",
				Integer.class, userId)).isEqualTo(1);

		// Signing out ends the session, so the old cookie can't be reused
		send(laptop, post("/api/v1/auth/logout"), null).andExpect(status().isNoContent());
		send(laptop, get("/api/v1/auth/me"), null).andExpect(status().isUnauthorized());
	}

	@Test
	void wrongPasswordShowsInSignInHistory() throws Exception {
		mvc.perform(post("/api/v1/auth/login").header("User-Agent", SAFARI_IPHONE).contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\",\"password\":\"not-it\"}")).andExpect(status().isUnauthorized());
		Cookie me = login(CHROME_WIN);
		JsonNode history = ok(me, get("/api/v1/me/account/security"), null).get("signIns");
		assertThat(history).hasSize(2);
		assertThat(history.get(0).get("success").asBoolean()).isTrue();
		assertThat(history.get(1).get("success").asBoolean()).isFalse();
		assertThat(history.get(1).get("reason").asText()).isEqualTo("Wrong password");
		assertThat(history.get(1).get("device").asText()).isEqualTo("iPhone");
	}

	@Test
	void changePasswordKeepsThisBrowserAndSignsOutTheRest() throws Exception {
		Cookie laptop = login(CHROME_WIN);
		Cookie phone = login(SAFARI_IPHONE);

		send(laptop, post("/api/v1/me/account/password"), "{\"currentPassword\":\"wrong\",\"newPassword\":\"brand-new-pass\"}")
				.andExpect(status().isBadRequest());
		send(laptop, post("/api/v1/me/account/password"), "{\"currentPassword\":\"" + PASSWORD + "\",\"newPassword\":\"short\"}")
				.andExpect(status().isBadRequest());
		send(laptop, post("/api/v1/me/account/password"), "{\"currentPassword\":\"" + PASSWORD + "\",\"newPassword\":\"" + PASSWORD + "\"}")
				.andExpect(status().isBadRequest());

		MvcResult r = send(laptop, post("/api/v1/me/account/password"),
				"{\"currentPassword\":\"" + PASSWORD + "\",\"newPassword\":\"brand-new-pass\"}").andExpect(status().isNoContent()).andReturn();
		Cookie fresh = r.getResponse().getCookie(SessionCookieService.COOKIE_NAME);
		assertThat(fresh).isNotNull();

		send(fresh, get("/api/v1/auth/me"), null).andExpect(status().isOk());
		send(phone, get("/api/v1/auth/me"), null).andExpect(status().isUnauthorized());
		send(laptop, get("/api/v1/auth/me"), null).andExpect(status().isUnauthorized());
		JsonNode sec = ok(fresh, get("/api/v1/me/account/security"), null);
		assertThat(sec.get("sessions")).hasSize(1);
		assertThat(sec.get("passwordChangedAt").isNull()).isFalse();
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM access_audit WHERE subject_user_id = ? AND action = 'PASSWORD_CHANGED'",
				Integer.class, userId)).isEqualTo(1);
	}

	@Test
	void accountDetailsPhotoAndBell() throws Exception {
		Cookie me = login(CHROME_WIN);

		send(me, put("/api/v1/me/account"), "{\"fullName\":\"  \"}").andExpect(status().isBadRequest());
		JsonNode acc = ok(me, put("/api/v1/me/account"), "{\"fullName\":\"Samantha Staff\",\"phone\":\"512-555-0199\",\"pronouns\":\"she/her\"}");
		assertThat(acc.get("fullName").asText()).isEqualTo("Samantha Staff");
		assertThat(acc.get("pronouns").asText()).isEqualTo("she/her");
		assertThat(ok(me, get("/api/v1/auth/me"), null).get("fullName").asText()).isEqualTo("Samantha Staff");

		// Photo: only real images, and only up to 2 MB
		MockMultipartFile fake = new MockMultipartFile("file", "x.png", "image/png", "<script>alert(1)</script>".getBytes());
		mvc.perform(multipart("/api/v1/me/account/photo").file(fake).cookie(me)).andExpect(status().isBadRequest());
		byte[] png = { (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0 };
		mvc.perform(multipart("/api/v1/me/account/photo").file(new MockMultipartFile("file", "me.png", "image/png", png)).cookie(me))
				.andExpect(status().isOk());
		MvcResult photo = send(me, get("/api/v1/me/account/photo"), null).andExpect(status().isOk()).andReturn();
		assertThat(photo.getResponse().getContentType()).isEqualTo("image/png");
		assertThat(photo.getResponse().getContentAsByteArray()).isEqualTo(png);
		assertThat(ok(me, get("/api/v1/me/account"), null).get("hasPhoto").asBoolean()).isTrue();
		ok(me, delete("/api/v1/me/account/photo"), null);
		send(me, get("/api/v1/me/account/photo"), null).andExpect(status().isNotFound());

		// Bell: unknown topics are dropped, missing ones stay on
		acc = ok(me, put("/api/v1/me/account/bell"), "{\"projects\":false,\"hacks\":true}");
		assertThat(acc.get("bell").get("projects").asBoolean()).isFalse();
		assertThat(acc.get("bell").get("calendar").asBoolean()).isTrue();
		assertThat(acc.get("bell").has("hacks")).isFalse();
	}

	@Test
	void personalDetailsSaveWithAHistoryLineAndEquipmentShows() throws Exception {
		Cookie me = login(CHROME_WIN);
		// Not linked yet: there's no record to change
		send(me, put("/api/v1/me/profile/personal"), "{\"mobilePhone\":\"512-555-0101\"}").andExpect(status().isNotFound());

		UUID staffId = linkStaffRecord();
		jdbc.update("INSERT INTO ops_assets (id, organization_id, asset_type, name, tag, serial, assigned_staff_id, it_username) "
				+ "VALUES (?, ?, 'Laptop', 'Front desk laptop', 'IT-0042', 'SN123', ?, 'secret-login')", UUID.randomUUID(), org, staffId);
		jdbc.update("INSERT INTO ops_assets (id, organization_id, asset_type, name) VALUES (?, ?, 'Printer', 'Shared printer')",
				UUID.randomUUID(), org);

		send(me, put("/api/v1/me/profile/personal"), "{\"mobilePhone\":\"512-555-0100\",\"personalEmail\":\"not-an-email\"}")
				.andExpect(status().isBadRequest());
		JsonNode prof = ok(me, put("/api/v1/me/profile/personal"), "{\"mobilePhone\":\"512-555-0100\",\"homePhone\":\"512-555-0300\","
				+ "\"personalEmail\":\"sam@mail.test\",\"street\":\"12 Elm St\",\"city\":\"Austin\",\"state\":\"TX\",\"zip\":\"78701\","
				+ "\"emergencyName\":\"Pat Staff\",\"emergencyRelationship\":\"Spouse\",\"emergencyPhone\":\"512-555-0400\"}");
		JsonNode rec = prof.get("record");
		assertThat(rec.get("homePhone").asText()).isEqualTo("512-555-0300");
		assertThat(rec.get("city").asText()).isEqualTo("Austin");
		assertThat(rec.get("emergencyName").asText()).isEqualTo("Pat Staff");
		// Job title is not something the person can change
		assertThat(rec.get("jobTitle").asText()).isEqualTo("Front desk");

		String detail = jdbc.queryForObject("SELECT detail FROM access_audit WHERE subject_user_id = ? AND action = 'PROFILE_UPDATED'",
				String.class, userId);
		// Mobile phone did not change, so it isn't listed
		assertThat(detail).contains("Home phone", "Personal email", "Home address", "Emergency contact").doesNotContain("Mobile");

		JsonNode gear = prof.get("equipment");
		assertThat(gear).hasSize(1);
		assertThat(gear.get(0).get("tag").asText()).isEqualTo("IT-0042");
		assertThat(gear.get(0).has("itUsername")).isFalse();

		// Saving the same values again adds no new history line
		ok(me, put("/api/v1/me/profile/personal"), "{\"mobilePhone\":\"512-555-0100\",\"homePhone\":\"512-555-0300\","
				+ "\"personalEmail\":\"sam@mail.test\",\"street\":\"12 Elm St\",\"city\":\"Austin\",\"state\":\"TX\",\"zip\":\"78701\","
				+ "\"emergencyName\":\"Pat Staff\",\"emergencyRelationship\":\"Spouse\",\"emergencyPhone\":\"512-555-0400\"}");
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM access_audit WHERE subject_user_id = ? AND action = 'PROFILE_UPDATED'",
				Integer.class, userId)).isEqualTo(1);
	}
}
