package com.crm.crm_backend.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.crm.crm_backend.calendar.application.MicrosoftClient;
import com.crm.crm_backend.calendar.application.MicrosoftClient.MicrosoftApiException;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Inbox phase 2 with Outlook: connect mail through the Microsoft popup, then reply, reply all, forward and send a
 * new email through Microsoft Graph (mocked), with attachments; a failed send removes its draft; the 3 MB limit;
 * attachments download; and a token refresh keeps the mail permissions.
 */
@TestPropertySource(properties = {
		"microsoft.enabled=true",
		"microsoft.client-id=ms-test-client",
		"microsoft.client-secret=ms-test-secret"
})
class OutlookMailIntegrationTest extends GoogleCalendarTestBase {

	static final String MAIL_SCOPES = "openid email profile offline_access User.Read Calendars.ReadWrite Mail.Read Mail.Send";

	@MockitoBean
	MicrosoftClient ms;
	@Autowired
	PatientRepository patients;

	record Call(String method, String path, JsonNode body) {
	}

	final List<Call> calls = new ArrayList<>();
	volatile boolean failSend;
	volatile String sentJson;

	@BeforeEach
	void fakeGraph() throws Exception {
		reset(ms);
		calls.clear();
		failSend = false;
		sentJson = "{\"value\":[]}";
		String inbox = """
				{"value":[{"id":"AAMk-mail-1","conversationId":"conv-1","subject":"Appointment question",
				  "bodyPreview":"Can I move my visit?","body":{"contentType":"text","content":"Can I move my visit to Friday?"},
				  "from":{"emailAddress":{"name":"Jane Patient","address":"Jane.Patient@example.com"}},
				  "toRecipients":[{"emailAddress":{"name":"Pat","address":"pat@practice365.example"}},
				                  {"emailAddress":{"name":"Lee","address":"lee@practice365.example"}}],
				  "ccRecipients":[],"receivedDateTime":"%s","hasAttachments":true,"isRead":false,"isDraft":false}]}
				""".formatted(Instant.now().minusSeconds(3600));
		when(ms.graphGet(anyString(), anyString())).thenAnswer(inv -> {
			String path = inv.getArgument(1);
			if (path.startsWith("/me/calendars?")) {
				return json.readTree("{\"value\":[]}");
			}
			if (path.startsWith("/me/mailFolders/inbox/messages?")) {
				return json.readTree(inbox);
			}
			if (path.startsWith("/me/mailFolders/sentitems/messages?")) {
				return json.readTree(sentJson);
			}
			if (path.startsWith("/me/messages/AAMk-mail-1/attachments?")) {
				return json.readTree("""
						{"value":[{"@odata.type":"#microsoft.graph.fileAttachment","id":"att-1","name":"card.pdf",
						  "contentType":"application/pdf","size":9,"isInline":false},
						 {"@odata.type":"#microsoft.graph.fileAttachment","id":"att-logo","name":"logo.png",
						  "contentType":"image/png","size":5,"isInline":true}]}""");
			}
			if (path.equals("/me/messages/AAMk-mail-1/attachments/att-1")) {
				return json.readTree("{\"@odata.type\":\"#microsoft.graph.fileAttachment\",\"name\":\"card.pdf\","
						+ "\"contentType\":\"application/pdf\",\"size\":9,\"contentBytes\":\""
						+ Base64.getEncoder().encodeToString("PDF-BYTES".getBytes(StandardCharsets.UTF_8)) + "\"}");
			}
			throw new MicrosoftApiException(404, "Not found", "ErrorItemNotFound");
		});
		when(ms.graphSend(anyString(), anyString(), anyString(), any())).thenAnswer(inv -> {
			Call c = new Call(inv.getArgument(1), inv.getArgument(2), inv.getArgument(3));
			calls.add(c);
			if (c.path().endsWith("/createReply") || c.path().endsWith("/createReplyAll") || c.path().endsWith("/createForward")) {
				return json.readTree("{\"id\":\"draft-1\"}");
			}
			if (failSend && c.path().endsWith("/send")) {
				throw new MicrosoftApiException(403, "Access is denied.", "ErrorAccessDenied");
			}
			return json.createObjectNode();
		});
	}

	private void connectOutlookMail(Person who) throws Exception {
		Map<String, Object> claims = Map.of("oid", "oid-" + who.userId(), "preferred_username", "Pat@Practice365.example",
				"name", "Pat Provider", "tid", "tenant-1");
		when(ms.exchangeCode("ms-code", true)).thenReturn(json.readTree(json.writeValueAsString(Map.of(
				"access_token", "ms-access", "refresh_token", "ms-refresh", "expires_in", 3600,
				"scope", MAIL_SCOPES, "id_token", idToken(claims)))));
		when(ms.authorizeUrl(anyString(), anyString(), eq(true))).thenReturn("https://login.microsoftonline.com/common/oauth2/v2.0/authorize?mail");
		mvc.perform(get("/api/v1/mail/connect-url").param("provider", "MICROSOFT").cookie(who.cookie())).andExpect(status().isOk());
		ArgumentCaptor<String> state = ArgumentCaptor.forClass(String.class);
		verify(ms, atLeastOnce()).authorizeUrl(state.capture(), eq(who.email()), eq(true));
		String page = mvc.perform(get("/api/v1/calendar/microsoft/oauth/callback").param("code", "ms-code")
				.param("state", state.getValue())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(page).contains("Outlook email and calendar are connected");
	}

	private JsonNode send(Person who, String message, byte[] file, int expect) throws Exception {
		var req = multipart("/api/v1/mail/send")
				.file(new MockMultipartFile("message", "", "application/json", message.getBytes(StandardCharsets.UTF_8)));
		if (file != null) {
			req.file(new MockMultipartFile("files", "note.txt", "text/plain", file));
		}
		var res = mvc.perform(req.cookie(who.cookie())).andReturn().getResponse();
		assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(expect);
		return res.getContentAsString().isBlank() ? null : json.readTree(res.getContentAsString());
	}

	private List<Call> since(int from) {
		return new ArrayList<>(calls.subList(from, calls.size()));
	}

	@Test
	void outlookReplyForwardAndNewEmail() throws Exception {
		Patient p = new Patient();
		p.setOrganizationId(org);
		p.setFullName("Jane Patient");
		p.setEmail("jane.patient@example.com");
		p.setConsentEmail(true);
		patients.saveAndFlush(p);

		connectOutlookMail(owner);
		JsonNode synced = json.readTree(mvc.perform(post("/api/v1/mail/sync").cookie(owner.cookie()))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
		assertThat(synced.path("added").asInt()).isEqualTo(1);
		JsonNode box = synced.path("status").path("mailboxes").get(0);
		assertThat(box.path("provider").asText()).isEqualTo("MICROSOFT");
		assertThat(box.path("canSend").asBoolean()).isTrue();
		String m1 = getJson(owner, "/api/v1/mail/messages?folder=INBOX").path("items").get(0).path("id").asText();

		// Attachments: inline pictures are left out; files download.
		JsonNode atts = getJson(owner, "/api/v1/mail/messages/" + m1 + "/attachments");
		assertThat(atts).hasSize(1);
		assertThat(atts.get(0).path("key").asText()).isEqualTo("att-1");
		byte[] pdf = mvc.perform(get("/api/v1/mail/messages/" + m1 + "/attachments/download").param("key", "att-1")
				.cookie(owner.cookie())).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
		assertThat(new String(pdf, StandardCharsets.UTF_8)).isEqualTo("PDF-BYTES");

		// Reply: Outlook makes the draft, Utessa sets text and recipients, adds the file, then sends.
		int mark = calls.size();
		send(owner, "{\"mode\":\"REPLY\",\"replyToId\":\"" + m1 + "\",\"to\":[\"Jane Patient <jane.patient@example.com>\"],"
				+ "\"subject\":\"Re: Appointment question\",\"body\":\"Friday works.\"}", "hello file".getBytes(StandardCharsets.UTF_8), 200);
		List<Call> reply = since(mark);
		assertThat(reply).extracting(c -> c.method() + " " + c.path()).containsExactly(
				"POST /me/messages/AAMk-mail-1/createReply",
				"PATCH /me/messages/draft-1",
				"POST /me/messages/draft-1/attachments",
				"POST /me/messages/draft-1/send");
		JsonNode patch = reply.get(1).body();
		assertThat(patch.path("body").path("contentType").asText()).isEqualTo("Text");
		assertThat(patch.path("body").path("content").asText()).isEqualTo("Friday works.");
		assertThat(patch.path("toRecipients").get(0).path("emailAddress").path("address").asText()).isEqualTo("jane.patient@example.com");
		assertThat(patch.path("subject").asText()).isEqualTo("Re: Appointment question");
		JsonNode file = reply.get(2).body();
		assertThat(file.path("@odata.type").asText()).isEqualTo("#microsoft.graph.fileAttachment");
		assertThat(file.path("name").asText()).isEqualTo("note.txt");
		assertThat(new String(Base64.getDecoder().decode(file.path("contentBytes").asText()), StandardCharsets.UTF_8)).isEqualTo("hello file");

		// Reply all uses Outlook's reply-all draft.
		mark = calls.size();
		send(owner, "{\"mode\":\"REPLY_ALL\",\"replyToId\":\"" + m1 + "\",\"to\":[\"jane.patient@example.com\"],"
				+ "\"cc\":[\"lee@practice365.example\"],\"subject\":\"Re: Appointment question\",\"body\":\"Copying Lee.\"}", null, 200);
		List<Call> all = since(mark);
		assertThat(all.get(0).path()).isEqualTo("/me/messages/AAMk-mail-1/createReplyAll");
		assertThat(all.get(1).body().path("ccRecipients").get(0).path("emailAddress").path("address").asText())
				.isEqualTo("lee@practice365.example");

		// Forward: Outlook's forward draft keeps the original attachments, so none are uploaded again.
		mark = calls.size();
		send(owner, "{\"mode\":\"FORWARD\",\"replyToId\":\"" + m1 + "\",\"to\":[\"bo@vendor.example\"],"
				+ "\"subject\":\"Fwd: Appointment question\",\"body\":\"FYI\"}", null, 200);
		assertThat(since(mark)).extracting(c -> c.method() + " " + c.path()).containsExactly(
				"POST /me/messages/AAMk-mail-1/createForward",
				"PATCH /me/messages/draft-1",
				"POST /me/messages/draft-1/send");

		// New email: one sendMail call, saved to Sent Items, with the file.
		mark = calls.size();
		send(owner, "{\"mode\":\"NEW\",\"to\":[\"bo@vendor.example\"],\"cc\":[\"lee@practice365.example\"],"
				+ "\"subject\":\"Supplies\",\"body\":\"Please send the order.\"}", "hello file".getBytes(StandardCharsets.UTF_8), 200);
		List<Call> fresh = since(mark);
		assertThat(fresh).hasSize(1);
		assertThat(fresh.get(0).method() + " " + fresh.get(0).path()).isEqualTo("POST /me/sendMail");
		JsonNode sendMail = fresh.get(0).body();
		assertThat(sendMail.path("saveToSentItems").asBoolean()).isTrue();
		assertThat(sendMail.path("message").path("subject").asText()).isEqualTo("Supplies");
		assertThat(sendMail.path("message").path("toRecipients").get(0).path("emailAddress").path("address").asText()).isEqualTo("bo@vendor.example");
		assertThat(sendMail.path("message").path("attachments").get(0).path("name").asText()).isEqualTo("note.txt");

		// The sent email comes back through the next sync, into Sent, linked to the patient.
		sentJson = """
				{"value":[{"id":"AAMk-sent-1","conversationId":"conv-1","subject":"Re: Appointment question",
				  "bodyPreview":"Friday works.","body":{"contentType":"text","content":"Friday works."},
				  "from":{"emailAddress":{"name":"Pat","address":"pat@practice365.example"}},
				  "toRecipients":[{"emailAddress":{"name":"Jane Patient","address":"jane.patient@example.com"}}],
				  "ccRecipients":[],"receivedDateTime":"%1$s","sentDateTime":"%1$s","hasAttachments":true,"isRead":true,"isDraft":false}]}
				""".formatted(Instant.now().minusSeconds(60));
		mvc.perform(post("/api/v1/mail/sync").cookie(owner.cookie())).andExpect(status().isOk());
		JsonNode sent = getJson(owner, "/api/v1/mail/messages?folder=SENT");
		assertThat(sent.path("total").asLong()).isEqualTo(1);
		assertThat(sent.path("items").get(0).path("link").path("type").asText()).isEqualTo("PATIENT");
	}

	@Test
	void aFailedOutlookSendRemovesItsDraft() throws Exception {
		connectOutlookMail(owner);
		mvc.perform(post("/api/v1/mail/sync").cookie(owner.cookie())).andExpect(status().isOk());
		String m1 = getJson(owner, "/api/v1/mail/messages?folder=INBOX").path("items").get(0).path("id").asText();
		failSend = true;
		int mark = calls.size();
		JsonNode r = send(owner, "{\"mode\":\"REPLY\",\"replyToId\":\"" + m1 + "\",\"to\":[\"x@example.com\"],"
				+ "\"subject\":\"Re\",\"body\":\"Hi\"}", null, 409);
		assertThat(r.path("message").asText()).contains("Outlook did not send the email").contains("Access is denied");
		assertThat(since(mark)).extracting(c -> c.method() + " " + c.path()).endsWith("DELETE /me/messages/draft-1");
	}

	@Test
	void outlookAttachmentsAreLimitedTo3Mb() throws Exception {
		connectOutlookMail(owner);
		byte[] big = new byte[3 * 1024 * 1024 + 1];
		int mark = calls.size();
		JsonNode r = send(owner, "{\"mode\":\"NEW\",\"to\":[\"x@example.com\"],\"subject\":\"Big\",\"body\":\"x\"}", big, 400);
		assertThat(r.path("message").asText()).contains("3 MB").contains("Outlook");
		assertThat(since(mark)).isEmpty();
	}

	@Test
	void aTokenRefreshKeepsTheMailPermissions() throws Exception {
		connectOutlookMail(owner);
		CalConnection c = connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "MICROSOFT").orElseThrow();
		assertThat(c.getScopes()).contains("Mail.Read").contains("Mail.Send");
		c.setAccessExpiresAt(Instant.now().minusSeconds(10));
		connections.save(c);
		when(ms.refresh("ms-refresh", true, true)).thenReturn(json.readTree(json.writeValueAsString(Map.of(
				"access_token", "ms-access-2", "refresh_token", "ms-refresh-2", "expires_in", 3600, "scope", MAIL_SCOPES))));
		mvc.perform(post("/api/v1/mail/sync").cookie(owner.cookie())).andExpect(status().isOk());
		verify(ms, atLeastOnce()).refresh("ms-refresh", true, true);
		assertThat(getJson(owner, "/api/v1/mail/status").path("mailboxes").get(0).path("canSend").asBoolean()).isTrue();
	}

	@Test
	void outlookTeamMailboxAsksForMailOnlyAndRenewsWithMailOnly() throws Exception {
		Map<String, Object> claims = Map.of("oid", "oid-frontdesk", "preferred_username", "FrontDesk@Practice365.example",
				"name", "Front desk", "tid", "tenant-1");
		when(ms.exchangeTeamMailCode("ms-team")).thenReturn(json.readTree(json.writeValueAsString(Map.of(
				"access_token", "ms-team-access", "refresh_token", "ms-team-refresh", "expires_in", 3600,
				"scope", MicrosoftClient.TEAM_MAIL_SCOPES, "id_token", idToken(claims)))));
		when(ms.authorizeTeamMailUrl(anyString())).thenReturn("https://login.microsoftonline.com/common/oauth2/v2.0/authorize?team");
		mvc.perform(get("/api/v1/mail/team/connect-url").param("provider", "MICROSOFT").cookie(owner.cookie())).andExpect(status().isOk());
		ArgumentCaptor<String> state = ArgumentCaptor.forClass(String.class);
		verify(ms, atLeastOnce()).authorizeTeamMailUrl(state.capture());
		String page = mvc.perform(get("/api/v1/calendar/microsoft/oauth/callback").param("code", "ms-team")
				.param("state", state.getValue())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(page).contains("The team mailbox frontdesk@practice365.example is connected");
		assertThat(MicrosoftClient.TEAM_MAIL_SCOPES).doesNotContain("Calendars");

		// Not the owner's own Microsoft account.
		assertThat(connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "MICROSOFT")).isEmpty();
		CalConnection c = connections.findTeam(org).get(0);
		c.setAccessExpiresAt(Instant.now().minusSeconds(10));
		connections.save(c);
		when(ms.refreshTeamMail("ms-team-refresh")).thenReturn(json.readTree(json.writeValueAsString(Map.of(
				"access_token", "ms-team-access-2", "refresh_token", "ms-team-refresh-2", "expires_in", 3600,
				"scope", MicrosoftClient.TEAM_MAIL_SCOPES))));
		JsonNode synced = json.readTree(mvc.perform(post("/api/v1/mail/sync").cookie(owner.cookie()))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
		verify(ms, atLeastOnce()).refreshTeamMail("ms-team-refresh");
		JsonNode team = synced.path("status").path("teamMailboxes").get(0);
		assertThat(team.path("provider").asText()).isEqualTo("MICROSOFT");
		assertThat(team.path("unread").asLong()).isEqualTo(1);
		assertThat(team.path("canSend").asBoolean()).isTrue();
		assertThat(synced.path("status").path("mailboxes")).isEmpty();
	}
}
