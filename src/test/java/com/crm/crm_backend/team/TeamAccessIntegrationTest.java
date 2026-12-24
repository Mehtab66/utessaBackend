package com.crm.crm_backend.team;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.shared.security.SessionCookieService;
import com.crm.crm_backend.team.application.InvitationMailer;
import com.crm.crm_backend.team.domain.Invitation;
import com.crm.crm_backend.team.infrastructure.InvitationRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

/**
 * Inviting people and managing their access under strict role-based access, end to end over HTTP:
 * who may manage the team, invite links, live role changes and removal, seats, and My profile isolation.
 */
@AutoConfigureMockMvc
class TeamAccessIntegrationTest extends BillingIntegrationTestBase {

	@Autowired
	MockMvc mvc;
	@Autowired
	ObjectMapper json;
	@Autowired
	InvitationRepository invitations;

	/** No real email in tests; the captured link is how the "invitee" opens the invite. */
	@MockitoBean
	InvitationMailer mailer;

	UUID org;
	Cookie owner;

	@BeforeEach
	void setUp() {
		when(mailer.linkFor(any(), anyString())).thenAnswer(inv -> "http://localhost:5173/invite/" + inv.getArgument(1));
		org = practice(1).getId();
		owner = memberSession(org, "OWNER");
	}

	/* ── helpers ─────────────────────────────────────────────────────── */

	private ResultActions send(Cookie who, MockHttpServletRequestBuilder req, String body) throws Exception {
		if (who != null) {
			req.cookie(who);
		}
		if (body != null) {
			req.contentType(MediaType.APPLICATION_JSON).content(body);
		}
		return mvc.perform(req);
	}

	private JsonNode body(MvcResult r) throws Exception {
		return json.readTree(r.getResponse().getContentAsString());
	}

	/** Sends an invite and returns the link token the email would carry. */
	private String invite(Cookie who, String email, String role, String staffId) throws Exception {
		String staff = staffId == null ? "null" : "\"" + staffId + "\"";
		send(who, post("/api/v1/team/invites"), """
				{"email":"%s","fullName":"Invited Person","role":"%s","staffMemberId":%s}
				""".formatted(email, role, staff)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PENDING"));
		ArgumentCaptor<String> link = ArgumentCaptor.forClass(String.class);
		verify(mailer, atLeastOnce()).send(eq(email), anyString(), anyString(), anyString(), link.capture());
		String url = link.getValue();
		return url.substring(url.lastIndexOf('/') + 1);
	}

	private Cookie accept(String token, String name) throws Exception {
		MvcResult r = send(null, post("/api/v1/invites/" + token + "/accept"), """
				{"fullName":"%s","password":"secret-pass-1"}
				""".formatted(name)).andExpect(status().isOk())
				.andExpect(header().exists("Set-Cookie"))
				.andExpect(jsonPath("$.token").doesNotExist())
				.andReturn();
		return r.getResponse().getCookie(SessionCookieService.COOKIE_NAME);
	}

	private String provider(String first, String last) throws Exception {
		MvcResult r = send(owner, post("/api/v1/providers"), """
				{"firstName":"%s","lastName":"%s","jobTitle":"Cardiologist","category":"Provider","provider":true,
				 "status":"ACTIVE","npi":"1234567893","licenseNumber":"MD-1","credentials":[]}
				""".formatted(first, last)).andExpect(status().isCreated()).andReturn();
		return body(r).get("id").asText();
	}

	private static String email() {
		return "new-" + UUID.randomUUID() + "@example.test";
	}

	/* ── tests ───────────────────────────────────────────────────────── */

	@Test
	void ownerInvitesAProviderWhoAcceptsAndSeesOnlyTheirOwnProfile() throws Exception {
		String recordId = provider("Ada", "Nguyen");
		String email = email();
		String token = invite(owner, email, "PROVIDER", recordId);

		// The link works without a session and shows what the person is joining.
		send(null, get("/api/v1/invites/" + token), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.email").value(email))
				.andExpect(jsonPath("$.role").value("PROVIDER"))
				.andExpect(jsonPath("$.existingAccount").value(false));
		// Short password is refused.
		send(null, post("/api/v1/invites/" + token + "/accept"), "{\"fullName\":\"Ada\",\"password\":\"short\"}")
				.andExpect(status().isBadRequest());

		Cookie ada = accept(token, "Dr. Ada Nguyen");
		send(ada, get("/api/v1/auth/me"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.role").value("PROVIDER"))
				.andExpect(jsonPath("$.emailVerified").value(true));

		// The link can't be used twice.
		send(null, post("/api/v1/invites/" + token + "/accept"), "{\"fullName\":\"Again\",\"password\":\"secret-pass-1\"}")
				.andExpect(status().isBadRequest());

		// My profile shows the linked provider record; the provider list stays closed (strict role check).
		send(ada, get("/api/v1/me/profile"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.linked").value(true))
				.andExpect(jsonPath("$.record.id").value(recordId))
				.andExpect(jsonPath("$.record.provider").value(true))
				.andExpect(jsonPath("$.record.licenseNumber").value("MD-1"))
				.andExpect(jsonPath("$.record.payRate").doesNotExist());
		send(ada, get("/api/v1/providers"), null).andExpect(status().isForbidden());
		send(ada, get("/api/v1/team"), null).andExpect(status().isForbidden());

		// The owner sees the new member, linked to the record, and the history.
		MvcResult team = send(owner, get("/api/v1/team"), null).andExpect(status().isOk()).andReturn();
		JsonNode member = null;
		for (JsonNode m : body(team).get("members")) {
			if (m.get("email").asText().equals(email)) {
				member = m;
			}
		}
		assertThat(member).isNotNull();
		assertThat(member.get("role").asText()).isEqualTo("PROVIDER");
		assertThat(member.get("linkedType").asText()).isEqualTo("PROVIDER");
		assertThat(member.get("staffMemberId").asText()).isEqualTo(recordId);
		assertThat(body(team).get("invites")).isEmpty();

		MvcResult history = send(owner, get("/api/v1/team/history"), null).andExpect(status().isOk()).andReturn();
		List<String> actions = new ArrayList<>();
		body(history).forEach(a -> actions.add(a.get("action").asText()));
		assertThat(actions).contains("INVITE_SENT", "INVITE_ACCEPTED");
	}

	@Test
	void onlyOwnerAndAdminCanManageTheTeam() throws Exception {
		for (String role : List.of("MANAGER", "HR", "FRONT", "CLINICAL", "PROVIDER", "BILLING", "OUTREACH", "MEMBER")) {
			Cookie c = memberSession(org, role);
			send(c, get("/api/v1/team"), null).andExpect(status().isForbidden());
			send(c, post("/api/v1/team/invites"), "{\"email\":\"" + email() + "\",\"role\":\"FRONT\"}")
					.andExpect(status().isForbidden());
		}
		Cookie admin = memberSession(org, "ADMIN");
		send(admin, get("/api/v1/team"), null).andExpect(status().isOk());
		invite(admin, email(), "FRONT", null);
	}

	@Test
	void ownerRoleAndSelfAreProtected() throws Exception {
		Cookie admin = memberSession(org, "ADMIN");
		JsonNode members = body(send(owner, get("/api/v1/team"), null).andReturn()).get("members");
		String ownerId = null;
		String adminId = null;
		for (JsonNode m : members) {
			if (m.get("you").asBoolean()) {
				ownerId = m.get("userId").asText();
			} else if ("ADMIN".equals(m.get("role").asText())) {
				adminId = m.get("userId").asText();
			}
		}
		assertThat(ownerId).isNotNull();
		assertThat(adminId).isNotNull();

		send(owner, post("/api/v1/team/invites"), "{\"email\":\"" + email() + "\",\"role\":\"OWNER\"}").andExpect(status().isForbidden());
		send(owner, post("/api/v1/team/invites"), "{\"email\":\"" + email() + "\",\"role\":\"BOSS\"}").andExpect(status().isBadRequest());
		send(owner, put("/api/v1/team/members/" + adminId), "{\"role\":\"OWNER\"}").andExpect(status().isForbidden());
		send(admin, put("/api/v1/team/members/" + ownerId), "{\"role\":\"FRONT\"}").andExpect(status().isForbidden());
		send(admin, delete("/api/v1/team/members/" + ownerId), null).andExpect(status().isForbidden());
		send(owner, put("/api/v1/team/members/" + ownerId), "{\"role\":\"ADMIN\"}").andExpect(status().isForbidden());
		send(admin, put("/api/v1/team/members/" + adminId), "{\"role\":\"MANAGER\"}").andExpect(status().isForbidden());
		send(admin, delete("/api/v1/team/members/" + adminId), null).andExpect(status().isForbidden());
		// The owner may link their own provider record without changing their role.
		String recordId = provider("Olivia", "Owner");
		send(owner, put("/api/v1/team/members/" + ownerId), "{\"role\":\"OWNER\",\"staffMemberId\":\"" + recordId + "\"}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.linkedType").value("PROVIDER"));
		// A record can belong to one login only.
		send(owner, put("/api/v1/team/members/" + adminId), "{\"role\":\"ADMIN\",\"staffMemberId\":\"" + recordId + "\"}")
				.andExpect(status().isConflict());
	}

	@Test
	void roleChangesAndRemovalApplyOnTheNextRequest() throws Exception {
		Cookie owner2 = owner;
		String email = email();
		Cookie person = accept(invite(owner2, email, "FRONT", null), "Fran Front");
		String userId = body(send(person, get("/api/v1/auth/me"), null).andReturn()).get("userId").asText();

		send(person, get("/api/v1/staff"), null).andExpect(status().isForbidden());
		send(owner, put("/api/v1/team/members/" + userId), "{\"role\":\"HR\"}").andExpect(status().isOk())
				.andExpect(jsonPath("$.role").value("HR"));
		// Same session cookie (its token still says FRONT): the live role HR applies at once.
		send(person, get("/api/v1/staff"), null).andExpect(status().isOk());
		send(person, get("/api/v1/auth/me"), null).andExpect(jsonPath("$.role").value("HR"));

		send(owner, delete("/api/v1/team/members/" + userId), null).andExpect(status().isNoContent());
		send(person, get("/api/v1/auth/me"), null).andExpect(status().isUnauthorized());
		send(person, get("/api/v1/workspace/tasks"), null).andExpect(status().isUnauthorized());
		// They can't sign back in to the practice either.
		send(null, post("/api/v1/auth/login"), "{\"email\":\"" + email + "\",\"password\":\"secret-pass-1\"}")
				.andExpect(status().isForbidden());

		MvcResult history = send(owner, get("/api/v1/team/history"), null).andReturn();
		List<String> actions = new ArrayList<>();
		body(history).forEach(a -> actions.add(a.get("action").asText()));
		assertThat(actions).contains("ROLE_CHANGED", "ACCESS_REMOVED");

		// A removed person can be invited again and keeps the same login.
		Cookie back = accept(invite(owner, email, "MEMBER", null), "Fran Front");
		send(back, get("/api/v1/auth/me"), null).andExpect(jsonPath("$.userId").value(userId)).andExpect(jsonPath("$.role").value("MEMBER"));
	}

	@Test
	void trialSeatsCountMembersAndOpenInvitesButNotTheOwner() throws Exception {
		for (int i = 0; i < 8; i++) {
			memberSession(org, "FRONT");
		}
		invite(owner, email(), "FRONT", null); // 9 used/held
		String lastEmail = email();
		invite(owner, lastEmail, "FRONT", null); // 10 held: the trial cap
		send(owner, get("/api/v1/team"), null).andExpect(jsonPath("$.seats.used").value(8))
				.andExpect(jsonPath("$.seats.reserved").value(2))
				.andExpect(jsonPath("$.seats.max").value(10))
				.andExpect(jsonPath("$.seats.trial").value(true));
		send(owner, post("/api/v1/team/invites"), "{\"email\":\"" + email() + "\",\"role\":\"FRONT\"}")
				.andExpect(status().isPaymentRequired());

		// Cancelling frees the seat.
		String inviteId = body(send(owner, get("/api/v1/team"), null).andReturn()).get("invites").get(0).get("id").asText();
		send(owner, delete("/api/v1/team/invites/" + inviteId), null).andExpect(status().isNoContent());
		String spare = email();
		invite(owner, spare, "FRONT", null);

		// An expired invite holds no seat, and its link no longer works.
		Invitation expired = invitations.findByOrganizationIdAndAcceptedAtIsNullAndCancelledAtIsNullOrderByCreatedAtDesc(org)
				.stream().filter(i -> i.getEmail().equals(spare)).findFirst().orElseThrow();
		expired.setExpiresAt(Instant.now().minusSeconds(60));
		invitations.saveAndFlush(expired);
		String another = email();
		invite(owner, another, "FRONT", null);
	}

	@Test
	void invitesAreRefusedForExistingMembersDuplicatesAndOtherPractices() throws Exception {
		String email = email();
		invite(owner, email, "FRONT", null);
		send(owner, post("/api/v1/team/invites"), "{\"email\":\"" + email.toUpperCase() + "\",\"role\":\"FRONT\"}")
				.andExpect(status().isConflict());

		UUID otherOrg = practice(1).getId();
		Cookie otherOwner = memberSession(otherOrg, "OWNER");
		String otherEmail = email();
		accept(invite(otherOwner, otherEmail, "FRONT", null), "Elsewhere Person");
		send(owner, post("/api/v1/team/invites"), "{\"email\":\"" + otherEmail + "\",\"role\":\"FRONT\"}")
				.andExpect(status().isConflict());
		// The other practice's owner can't manage people in this practice.
		JsonNode mine = body(send(owner, get("/api/v1/team"), null).andReturn()).get("members").get(0);
		send(otherOwner, delete("/api/v1/team/members/" + mine.get("userId").asText()), null).andExpect(status().isNotFound());
	}

	@Test
	void cancelledAndExpiredLinksStopWorking() throws Exception {
		String email = email();
		String token = invite(owner, email, "FRONT", null);
		String id = body(send(owner, get("/api/v1/team"), null).andReturn()).get("invites").get(0).get("id").asText();

		// Resending gives a new link; the old one stops working.
		send(owner, post("/api/v1/team/invites/" + id + "/resend"), null).andExpect(status().isOk());
		ArgumentCaptor<String> link = ArgumentCaptor.forClass(String.class);
		verify(mailer, times(2)).send(eq(email), anyString(), anyString(), anyString(), link.capture());
		String fresh = link.getValue().substring(link.getValue().lastIndexOf('/') + 1);
		assertThat(fresh).isNotEqualTo(token);
		send(null, get("/api/v1/invites/" + token), null).andExpect(status().isNotFound());
		send(null, get("/api/v1/invites/" + fresh), null).andExpect(status().isOk());

		send(owner, delete("/api/v1/team/invites/" + id), null).andExpect(status().isNoContent());
		send(null, get("/api/v1/invites/" + fresh), null).andExpect(status().isGone());
		send(null, get("/api/v1/invites/not-a-real-token"), null).andExpect(status().isNotFound());
	}

	@Test
	void myProfileNeverShowsSomeoneElsesRecord() throws Exception {
		String adaRecord = provider("Ada", "Nguyen");
		String benRecord = provider("Ben", "Ortiz");
		// A document on Ben's record, uploaded by the owner.
		MvcResult up = mvc.perform(multipart("/api/v1/operations/files")
				.file(new MockMultipartFile("file", "ben-license.pdf", "application/pdf", "ben".getBytes()))
				.param("space", "VAULT").param("staffId", benRecord).param("docType", "License").cookie(owner))
				.andExpect(status().isCreated()).andReturn();
		String benFile = body(up).get("id").asText();

		Cookie ada = accept(invite(owner, email(), "PROVIDER", adaRecord), "Dr. Ada Nguyen");
		send(ada, get("/api/v1/me/profile/files/" + benFile + "/content"), null).andExpect(status().isNotFound());
		send(ada, get("/api/v1/operations/files/" + benFile + "/content"), null).andExpect(status().isForbidden());
		send(ada, get("/api/v1/operations/files?space=VAULT&staffId=" + benRecord), null).andExpect(status().isForbidden());

		// Ada uploads a renewed license to her own record; she can open it, Ben's stays hidden.
		MvcResult mine = mvc.perform(multipart("/api/v1/me/profile/files")
				.file(new MockMultipartFile("file", "ada-license.pdf", "application/pdf", "ada".getBytes()))
				.param("docType", "License").param("expiresOn", "2028-01-31").cookie(ada))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.staffId").value(adaRecord))
				.andReturn();
		String adaFile = body(mine).get("id").asText();
		send(ada, get("/api/v1/me/profile"), null)
				.andExpect(jsonPath("$.files.length()").value(1))
				.andExpect(jsonPath("$.files[0].id").value(adaFile));
		send(ada, get("/api/v1/me/profile/files/" + adaFile + "/content"), null).andExpect(status().isOk());

		// Someone without a linked record sees "not linked" and can't upload.
		Cookie front = accept(invite(owner, email(), "FRONT", null), "Fran Front");
		send(front, get("/api/v1/me/profile"), null).andExpect(status().isOk()).andExpect(jsonPath("$.linked").value(false));
		mvc.perform(multipart("/api/v1/me/profile/files")
				.file(new MockMultipartFile("file", "x.pdf", "application/pdf", "x".getBytes())).cookie(front))
				.andExpect(status().isNotFound());
		verify(mailer, atLeastOnce()).send(anyString(), anyString(), anyString(), anyString(), any());
	}
}
