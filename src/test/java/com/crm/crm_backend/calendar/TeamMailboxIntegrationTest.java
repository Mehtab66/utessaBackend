package com.crm.crm_backend.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;

import com.crm.crm_backend.calendar.application.GoogleClient;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.mail.domain.MailMessage;
import com.crm.crm_backend.mail.infrastructure.MailMailboxRepository;
import com.crm.crm_backend.mail.infrastructure.MailMessageRepository;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Inbox phase 3: an owner connects a shared Gmail address (email only) as a team mailbox and chooses members.
 * Members read, assign, answer and close its emails; non-members (owner included once removed) cannot see it; it
 * never shows as anyone's own mail or calendar; a person's own account cannot become a team mailbox.
 */
class TeamMailboxIntegrationTest extends GoogleCalendarTestBase {

	static final String TEAM_SCOPES = "openid https://www.googleapis.com/auth/userinfo.email "
			+ GoogleClient.SCOPE_GMAIL_READ + " " + GoogleClient.SCOPE_GMAIL_SEND;

	@Autowired
	PatientRepository patients;
	@Autowired
	MailMailboxRepository mailboxes;
	@Autowired
	MailMessageRepository messages;

	static String b64(String s) {
		return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
	}

	/** Runs the team mailbox popup flow and returns the callback page. */
	private String connectTeam(Person who, String sub, String email) throws Exception {
		when(google.exchangeCode("code-" + sub)).thenReturn(tokenResponse(TEAM_SCOPES, email, "practice.example", sub));
		when(google.authorizeTeamMailUrl(anyString())).thenReturn("https://accounts.google.com/o/oauth2/v2/auth?team");
		mvc.perform(get("/api/v1/mail/team/connect-url").param("provider", "GOOGLE").cookie(who.cookie())).andExpect(status().isOk());
		ArgumentCaptor<String> state = ArgumentCaptor.forClass(String.class);
		verify(google, atLeastOnce()).authorizeTeamMailUrl(state.capture());
		return mvc.perform(get("/api/v1/calendar/google/oauth/callback").param("code", "code-" + sub)
				.param("state", state.getValue())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
	}

	private void fakeTeamGmail(String sub) throws Exception {
		String token = "ya29.access-" + sub;
		when(google.gmailGet(eq(token), startsWith("/users/me/messages?")))
				.thenReturn(json.readTree("{\"messages\":[{\"id\":\"t1\"},{\"id\":\"t2\"}]}"));
		when(google.gmailGet(eq(token), startsWith("/users/me/messages/t1"))).thenReturn(json.readTree("""
				{"id":"t1","threadId":"th1","labelIds":["INBOX","UNREAD"],"snippet":"New referral","internalDate":"%d",
				 "payload":{"mimeType":"text/plain","headers":[
				   {"name":"From","value":"Jane Patient <jane.patient@example.com>"},
				   {"name":"To","value":"info@practice.example"},
				   {"name":"Message-ID","value":"<t1@mail.example>"},
				   {"name":"Subject","value":"Question about my visit"}],
				  "body":{"data":"%s"}}}
				""".formatted(System.currentTimeMillis() - 3_600_000, b64("Can I come on Friday?"))));
		when(google.gmailGet(eq(token), startsWith("/users/me/messages/t2"))).thenReturn(json.readTree("""
				{"id":"t2","threadId":"th2","labelIds":["INBOX","UNREAD"],"snippet":"Invoice","internalDate":"%d",
				 "payload":{"mimeType":"text/plain","headers":[
				   {"name":"From","value":"billing@vendor.example"},
				   {"name":"To","value":"info@practice.example"},
				   {"name":"Subject","value":"Invoice 42"}],
				  "body":{"data":"%s"}}}
				""".formatted(System.currentTimeMillis() - 7_200_000, b64("Please find the invoice."))));
		when(google.gmailPost(eq(token), eq("/users/me/messages/send"), any())).thenReturn(json.readTree("{\"id\":\"sent-1\"}"));
	}

	private JsonNode call(Person who, org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder req, Object body,
			int expect) throws Exception {
		if (body != null) {
			req.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
		}
		var res = mvc.perform(req.cookie(who.cookie())).andReturn().getResponse();
		assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(expect);
		return res.getContentAsString().isBlank() ? null : json.readTree(res.getContentAsString());
	}

	@Test
	void teamMailboxIsSharedWithMembersOnly() throws Exception {
		Person alice = person(org, "FRONT");
		Person bob = person(org, "FRONT");
		Patient p = new Patient();
		p.setOrganizationId(org);
		p.setFullName("Jane Patient");
		p.setEmail("jane.patient@example.com");
		p.setConsentEmail(true);
		patients.saveAndFlush(p);

		// Only owners and admins set up team mailboxes.
		call(alice, get("/api/v1/mail/team/connect-url").param("provider", "GOOGLE"), null, 403);
		call(alice, get("/api/v1/mail/team"), null, 403);

		fakeTeamGmail("sub-team");
		assertThat(connectTeam(owner, "sub-team", "info@practice.example"))
				.contains("The team mailbox info@practice.example is connected");

		// Stored as a team sign-in: not the owner's own Google account, so the calendar never sees it.
		List<CalConnection> team = connections.findTeam(org);
		assertThat(team).hasSize(1);
		assertThat(team.get(0).isTeam()).isTrue();
		assertThat(connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "GOOGLE")).isEmpty();
		assertThat(connections.findByProviderAndStatus("GOOGLE", "CONNECTED")).noneMatch(CalConnection::isTeam);

		JsonNode admin = getJson(owner, "/api/v1/mail/team");
		assertThat(admin.path("mailboxes")).hasSize(1);
		String boxId = admin.path("mailboxes").get(0).path("id").asText();
		assertThat(admin.path("mailboxes").get(0).path("members")).extracting(n -> n.path("id").asText())
				.containsExactly(owner.userId().toString());

		// Name it and add Alice.
		JsonNode saved = call(owner, put("/api/v1/mail/team/" + boxId),
				Map.of("name", "Front desk", "memberIds", List.of(owner.userId(), alice.userId())), 200);
		assertThat(saved.path("members")).hasSize(2);
		call(owner, put("/api/v1/mail/team/" + boxId), Map.of("memberIds", List.of(UUID.randomUUID())), 400);

		// Alice syncs it and sees it as a team mailbox, not as her own mail.
		JsonNode synced = call(alice, post("/api/v1/mail/sync"), null, 200);
		assertThat(synced.path("added").asInt()).isEqualTo(2);
		JsonNode teamStatus = synced.path("status").path("teamMailboxes").get(0);
		assertThat(teamStatus.path("name").asText()).isEqualTo("Front desk");
		assertThat(teamStatus.path("unread").asLong()).isEqualTo(2);
		assertThat(teamStatus.path("canSend").asBoolean()).isTrue();
		assertThat(synced.path("status").path("mailboxes")).isEmpty();
		assertThat(getJson(alice, "/api/v1/mail/messages?folder=INBOX").path("total").asLong()).isZero();
		assertThat(getJson(owner, "/api/v1/mail/messages?folder=INBOX").path("total").asLong()).isZero();

		JsonNode open = getJson(alice, "/api/v1/mail/messages?folder=INBOX&mailbox=" + boxId + "&status=OPEN");
		assertThat(open.path("total").asLong()).isEqualTo(2);
		String t1 = null;
		String t2 = null;
		for (JsonNode m : open.path("items")) {
			assertThat(m.path("team").path("mailboxName").asText()).isEqualTo("Front desk");
			assertThat(m.path("team").path("assignedId").isNull()).isTrue();
			if ("Question about my visit".equals(m.path("subject").asText())) {
				t1 = m.path("id").asText();
				assertThat(m.path("link").path("type").asText()).isEqualTo("PATIENT");
			} else {
				t2 = m.path("id").asText();
			}
		}
		JsonNode counts = getJson(alice, "/api/v1/mail/counts");
		assertThat(counts.path("teamUnread").asLong()).isEqualTo(2);
		assertThat(counts.path("connected").asBoolean()).isTrue();

		// Bob is not a member: he can't see the mailbox or its emails.
		assertThat(getJson(bob, "/api/v1/mail/status").path("teamMailboxes")).isEmpty();
		call(bob, get("/api/v1/mail/messages/" + t1), null, 404);
		call(bob, get("/api/v1/mail/messages").param("mailbox", boxId), null, 404);
		call(bob, post("/api/v1/mail/messages/" + t1 + "/assign"), Map.of("userId", bob.userId()), 404);
		assertThat(getJson(bob, "/api/v1/mail/counts").path("connected").asBoolean()).isFalse();

		// Assign: only to members.
		call(alice, post("/api/v1/mail/messages/" + t1 + "/assign"), Map.of("userId", bob.userId()), 400);
		JsonNode assigned = call(alice, post("/api/v1/mail/messages/" + t1 + "/assign"), Map.of("userId", alice.userId()), 200);
		assertThat(assigned.path("team").path("assignedName").asText()).isEqualTo("FRONT Tester");
		assertThat(getJson(alice, "/api/v1/mail/messages?mailbox=" + boxId + "&assigned=me").path("total").asLong()).isEqualTo(1);
		assertThat(getJson(alice, "/api/v1/mail/messages?mailbox=" + boxId + "&assigned=none").path("total").asLong()).isEqualTo(1);
		assertThat(getJson(alice, "/api/v1/mail/counts").path("assignedToMe").asLong()).isEqualTo(1);

		// The owner answers the unassigned email from the team address: it becomes theirs.
		var req = multipart("/api/v1/mail/send").file(new MockMultipartFile("message", "", "application/json",
				("{\"mode\":\"REPLY\",\"replyToId\":\"" + t2 + "\",\"to\":[\"billing@vendor.example\"],"
						+ "\"subject\":\"Re: Invoice 42\",\"body\":\"Paid.\"}").getBytes(StandardCharsets.UTF_8)));
		var res = mvc.perform(req.cookie(owner.cookie())).andReturn().getResponse();
		assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(200);
		assertThat(json.readTree(res.getContentAsString()).path("mailbox").asText()).isEqualTo("info@practice.example");
		ArgumentCaptor<JsonNode> sent = ArgumentCaptor.forClass(JsonNode.class);
		verify(google).gmailPost(eq("ya29.access-sub-team"), eq("/users/me/messages/send"), sent.capture());
		assertThat(sent.getValue().path("threadId").asText()).isEqualTo("th2");
		assertThat(messages.findById(UUID.fromString(t2)).orElseThrow().getAssignedUserId()).isEqualTo(owner.userId());

		// Done: leaves the open list, shows under Done, and no longer counts as assigned.
		JsonNode done = call(alice, post("/api/v1/mail/messages/" + t1 + "/done"), Map.of("done", true), 200);
		assertThat(done.path("team").path("done").asBoolean()).isTrue();
		assertThat(done.path("team").path("doneByName").asText()).isEqualTo("FRONT Tester");
		assertThat(getJson(alice, "/api/v1/mail/messages?mailbox=" + boxId + "&status=OPEN").path("total").asLong()).isEqualTo(1);
		assertThat(getJson(alice, "/api/v1/mail/messages?mailbox=" + boxId + "&status=DONE").path("total").asLong()).isEqualTo(1);
		assertThat(getJson(alice, "/api/v1/mail/counts").path("assignedToMe").asLong()).isZero();
		call(alice, post("/api/v1/mail/messages/" + t1 + "/done"), Map.of("done", false), 200);
		assertThat(getJson(alice, "/api/v1/mail/counts").path("assignedToMe").asLong()).isEqualTo(1);

		// Taking Alice off the list: her emails become unassigned and she loses access.
		call(owner, put("/api/v1/mail/team/" + boxId), Map.of("memberIds", List.of(owner.userId())), 200);
		MailMessage m1 = messages.findById(UUID.fromString(t1)).orElseThrow();
		assertThat(m1.getAssignedUserId()).isNull();
		call(alice, get("/api/v1/mail/messages/" + t1), null, 404);
		assertThat(getJson(alice, "/api/v1/mail/status").path("teamMailboxes")).isEmpty();

		// Removing the team mailbox ends the sign-in and deletes the copies in Utessa.
		call(alice, delete("/api/v1/mail/team/" + boxId), null, 403);
		call(owner, delete("/api/v1/mail/team/" + boxId), null, 204);
		assertThat(connections.findTeam(org)).isEmpty();
		assertThat(mailboxes.findById(UUID.fromString(boxId))).isEmpty();
		assertThat(messages.findById(UUID.fromString(t1))).isEmpty();
		verify(google, atLeastOnce()).revoke("1//refresh-sub-team");
	}

	@Test
	void aPersonsOwnAccountCannotBecomeATeamMailbox() throws Exception {
		// The owner's own Google account is connected for calendar and mail.
		when(google.exchangeCode("code-mine")).thenReturn(tokenResponse(ALL_SCOPES + " " + GoogleClient.SCOPE_GMAIL_READ,
				"dana@practice.example", "practice.example", "sub-mine"));
		when(google.calendarGet(eq("ya29.access-sub-mine"), anyString())).thenReturn(calendarList());
		when(google.authorizeUrl(anyString(), anyString(), eq(false), eq(true))).thenReturn("https://accounts.google.com/o/oauth2/v2/auth?gmail");
		mvc.perform(get("/api/v1/mail/connect-url").param("provider", "GOOGLE").cookie(owner.cookie())).andExpect(status().isOk());
		ArgumentCaptor<String> state = ArgumentCaptor.forClass(String.class);
		verify(google, atLeastOnce()).authorizeUrl(state.capture(), eq(owner.email()), eq(false), eq(true));
		mvc.perform(get("/api/v1/calendar/google/oauth/callback").param("code", "code-mine").param("state", state.getValue()))
				.andExpect(status().isOk());

		// Signing in to the same account as a team mailbox is refused.
		String page = connectTeam(owner, "sub-mine", "dana@practice.example");
		assertThat(page).contains("can't be a team mailbox");
		assertThat(connections.findTeam(org)).isEmpty();
		assertThat(connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "GOOGLE")).isPresent();
	}
}
