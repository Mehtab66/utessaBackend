package com.crm.crm_backend.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;

import com.crm.crm_backend.calendar.application.GoogleClient;
import com.crm.crm_backend.crm.domain.Activity;
import com.crm.crm_backend.crm.domain.ActivityType;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.infrastructure.ActivityRepository;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.mail.infrastructure.MailMailboxRepository;
import com.crm.crm_backend.mail.infrastructure.MailMessageRepository;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Inbox phase 1: connect Gmail through the Google popup, copy mail, link it to a patient by email address (with a
 * timeline entry), read it, unlink it by hand, keep other people out, and remove everything on disconnect.
 */
class MailInboxIntegrationTest extends GoogleCalendarTestBase {

	@Autowired
	PatientRepository patients;
	@Autowired
	ActivityRepository activities;
	@Autowired
	MailMailboxRepository mailboxes;
	@Autowired
	MailMessageRepository messages;
	@Autowired
	com.crm.crm_backend.operations.infrastructure.StaffMemberRepository staffMembers;

	static String b64(String s) {
		return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
	}

	private void connectGmail(Person who, String sub) throws Exception {
		connectGmail(who, sub, GoogleClient.SCOPE_GMAIL_READ);
	}

	private void connectGmail(Person who, String sub, String mailScopes) throws Exception {
		connectGmail(who, sub, mailScopes, "dana@practice.example");
	}

	private void connectGmail(Person who, String sub, String mailScopes, String email) throws Exception {
		when(google.exchangeCode("code-" + sub)).thenReturn(tokenResponse(ALL_SCOPES + " " + mailScopes,
				email, "practice.example", sub));
		when(google.calendarGet(eq("ya29.access-" + sub), anyString())).thenReturn(calendarList());
		when(google.authorizeUrl(anyString(), anyString(), eq(false), eq(true))).thenReturn("https://accounts.google.com/o/oauth2/v2/auth?gmail");
		mvc.perform(get("/api/v1/mail/connect-url").param("provider", "GOOGLE").cookie(who.cookie())).andExpect(status().isOk());
		ArgumentCaptor<String> state = ArgumentCaptor.forClass(String.class);
		verify(google, atLeastOnce()).authorizeUrl(state.capture(), eq(who.email()), eq(false), eq(true));
		String page = mvc.perform(get("/api/v1/calendar/google/oauth/callback").param("code", "code-" + sub)
				.param("state", state.getValue())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(page).contains("Gmail and Google Calendar are connected");
	}

	private void fakeGmail(String sub) throws Exception {
		String token = "ya29.access-" + sub;
		when(google.gmailGet(eq(token), startsWith("/users/me/messages?")))
				.thenReturn(json.readTree("{\"messages\":[{\"id\":\"m1\"},{\"id\":\"m2\"}]}"));
		when(google.gmailGet(eq(token), startsWith("/users/me/messages/m1"))).thenReturn(json.readTree("""
				{"id":"m1","threadId":"t1","labelIds":["INBOX","UNREAD"],"snippet":"Can I move my visit?","internalDate":"%d",
				 "payload":{"mimeType":"multipart/alternative","headers":[
				   {"name":"From","value":"\\"Jane Patient\\" <Jane.Patient@example.com>"},
				   {"name":"To","value":"dana@practice.example"},
				   {"name":"Subject","value":"Appointment question"}],
				  "partId":"","parts":[{"partId":"0","mimeType":"text/plain","body":{"data":"%s"}},
				           {"partId":"1","mimeType":"application/pdf","filename":"card.pdf","body":{"attachmentId":"a1","size":9}}]}}
				""".formatted(System.currentTimeMillis() - 3_600_000, b64("Hello,\nCan I move my visit to Friday?\nJane"))));
		when(google.gmailGet(eq(token), startsWith("/users/me/messages/m2"))).thenReturn(json.readTree("""
				{"id":"m2","threadId":"t2","labelIds":["SENT"],"snippet":"Order attached","internalDate":"%d",
				 "payload":{"mimeType":"text/html","headers":[
				   {"name":"From","value":"dana@practice.example"},
				   {"name":"To","value":"Bo <bo@unknown-vendor.example>"},
				   {"name":"Subject","value":"Supplies"}],
				  "body":{"data":"%s"}}}
				""".formatted(System.currentTimeMillis() - 7_200_000, b64("<p>Order <b>attached</b></p><p>Thanks</p>"))));
	}

	@Test
	void gmailIsReadLinkedToPatientAndStaysPrivate() throws Exception {
		Patient p = new Patient();
		p.setOrganizationId(org);
		p.setFullName("Jane Patient");
		p.setEmail("jane.patient@example.com");
		p = patients.saveAndFlush(p);

		connectGmail(owner, "sub-mail");
		fakeGmail("sub-mail");

		JsonNode synced = json.readTree(mvc.perform(post("/api/v1/mail/sync").cookie(owner.cookie()))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
		assertThat(synced.path("added").asInt()).isEqualTo(2);
		assertThat(synced.path("linked").asInt()).isEqualTo(1);
		assertThat(synced.path("status").path("unread").asLong()).isEqualTo(1);
		assertThat(synced.path("status").path("mailboxes").get(0).path("syncStatus").asText()).isEqualTo("OK");

		JsonNode inbox = getJson(owner, "/api/v1/mail/messages?folder=INBOX");
		assertThat(inbox.path("total").asLong()).isEqualTo(1);
		JsonNode row = inbox.path("items").get(0);
		assertThat(row.path("fromEmail").asText()).isEqualTo("jane.patient@example.com");
		assertThat(row.path("hasAttachments").asBoolean()).isTrue();
		assertThat(row.path("link").path("type").asText()).isEqualTo("PATIENT");
		assertThat(row.path("link").path("id").asText()).isEqualTo(p.getId().toString());
		String id = row.path("id").asText();

		JsonNode sent = getJson(owner, "/api/v1/mail/messages?folder=SENT");
		assertThat(sent.path("total").asLong()).isEqualTo(1);
		assertThat(sent.path("items").get(0).path("link").isNull()).isTrue();

		// The email is on the patient's timeline.
		var timeline = activities.findByOrganizationIdAndPatientIdOrderByOccurredAtDesc(org, p.getId());
		assertThat(timeline).extracting(Activity::getActivityType).contains(ActivityType.EMAIL);
		assertThat(timeline).extracting(Activity::getSubject).contains("Email received: Appointment question");

		// Opening reads the body and marks it read.
		JsonNode open = getJson(owner, "/api/v1/mail/messages/" + id);
		assertThat(open.path("body").asText()).contains("move my visit to Friday");
		assertThat(open.path("read").asBoolean()).isTrue();
		JsonNode sentOpen = getJson(owner, "/api/v1/mail/messages/" + sent.path("items").get(0).path("id").asText());
		assertThat(sentOpen.path("body").asText()).contains("Order attached").doesNotContain("<p>");
		// The formatted version is kept (cleaned) and shown like Gmail.
		assertThat(sentOpen.path("bodyHtml").asText()).contains("<b>attached</b>");
		assertThat(open.path("bodyHtml").isNull()).isTrue();
		// An email copied before the formatted version was kept: read once from Gmail when opened.
		var older = messages.findById(java.util.UUID.fromString(sent.path("items").get(0).path("id").asText())).orElseThrow();
		older.setBodyHtml(null);
		messages.saveAndFlush(older);
		assertThat(getJson(owner, "/api/v1/mail/messages/" + older.getId()).path("bodyHtml").asText()).contains("<b>attached</b>");
		assertThat(messages.findById(older.getId()).orElseThrow().getBodyHtml()).contains("<b>attached</b>");

		// Nobody else can read it, the owner's colleagues included.
		Person colleague = person(org, "ADMIN");
		mvc.perform(get("/api/v1/mail/messages/" + id).cookie(colleague.cookie())).andExpect(status().isNotFound());
		assertThat(getJson(colleague, "/api/v1/mail/messages").path("total").asLong()).isZero();

		// Unlink by hand: the timeline entry goes, and a new sync does not link it again.
		mvc.perform(put("/api/v1/mail/messages/" + id + "/link").cookie(owner.cookie())
				.contentType(MediaType.APPLICATION_JSON).content("{\"type\":null}")).andExpect(status().isOk());
		assertThat(activities.findByOrganizationIdAndPatientIdOrderByOccurredAtDesc(org, p.getId()))
				.extracting(Activity::getActivityType).doesNotContain(ActivityType.EMAIL);
		mvc.perform(post("/api/v1/mail/sync").cookie(owner.cookie())).andExpect(status().isOk());
		assertThat(getJson(owner, "/api/v1/mail/messages/" + id).path("link").path("type").isNull()).isTrue();

		// Link by hand through the record search.
		JsonNode found = getJson(owner, "/api/v1/mail/records?q=jane");
		assertThat(found.get(0).path("type").asText()).isEqualTo("PATIENT");
		mvc.perform(put("/api/v1/mail/messages/" + id + "/link").cookie(owner.cookie())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"type\":\"PATIENT\",\"id\":\"" + p.getId() + "\"}")).andExpect(status().isOk());
		assertThat(getJson(owner, "/api/v1/mail/messages/" + id).path("link").path("manual").asBoolean()).isTrue();

		// Disconnecting Google removes the mailbox and every copied email.
		UUID boxId = mailboxes.findByOrganizationIdAndUserIdOrderByProviderAsc(org, owner.userId()).get(0).getId();
		mvc.perform(post("/api/v1/calendar/google/disconnect").cookie(owner.cookie())).andExpect(status().isNoContent());
		assertThat(mailboxes.findById(boxId)).isEmpty();
		assertThat(messages.findAll().stream().filter(m -> m.getMailboxId().equals(boxId))).isEmpty();
	}

	@Test
	void switchingToAnotherGmailDoesNotKeepThePreviousInbox() throws Exception {
		Patient p = new Patient();
		p.setOrganizationId(org);
		p.setFullName("Jane Patient");
		p.setEmail("jane.patient@example.com");
		p = patients.saveAndFlush(p);

		connectGmail(owner, "sub-mail");
		fakeGmail("sub-mail");
		mvc.perform(post("/api/v1/mail/sync").cookie(owner.cookie())).andExpect(status().isOk());
		assertThat(getJson(owner, "/api/v1/mail/messages?folder=INBOX").path("total").asLong()).isEqualTo(1);
		assertThat(activities.findByOrganizationIdAndPatientIdOrderByOccurredAtDesc(org, p.getId()))
				.extracting(Activity::getActivityType).contains(ActivityType.EMAIL);
		UUID boxId = mailboxes.findByOrganizationIdAndUserIdOrderByProviderAsc(org, owner.userId()).get(0).getId();

		// Same Utessa user, a different Gmail: the first account's copies must go.
		connectGmail(owner, "sub-other", GoogleClient.SCOPE_GMAIL_READ, "other@gmail.example");
		JsonNode afterSwitch = getJson(owner, "/api/v1/mail/status");
		assertThat(afterSwitch.path("mailboxes").get(0).path("email").asText()).isEqualTo("other@gmail.example");
		assertThat(getJson(owner, "/api/v1/mail/messages?folder=INBOX").path("total").asLong()).isZero();
		assertThat(getJson(owner, "/api/v1/mail/messages?folder=SENT").path("total").asLong()).isZero();
		assertThat(messages.findByMailboxId(boxId)).isEmpty();
		assertThat(activities.findByOrganizationIdAndPatientIdOrderByOccurredAtDesc(org, p.getId()))
				.extracting(Activity::getActivityType).doesNotContain(ActivityType.EMAIL);

		when(google.gmailGet(eq("ya29.access-sub-other"), startsWith("/users/me/messages?")))
				.thenReturn(json.readTree("{\"messages\":[{\"id\":\"n1\"}]}"));
		when(google.gmailGet(eq("ya29.access-sub-other"), startsWith("/users/me/messages/n1"))).thenReturn(json.readTree("""
				{"id":"n1","threadId":"tn1","labelIds":["INBOX"],"snippet":"Second account","internalDate":"%d",
				 "payload":{"mimeType":"text/plain","headers":[
				   {"name":"From","value":"Sam <sam@example.com>"},
				   {"name":"To","value":"other@gmail.example"},
				   {"name":"Subject","value":"Only the new inbox"}],
				  "body":{"data":"%s"}}}
				""".formatted(System.currentTimeMillis() - 1_800_000, b64("Hello from the other Gmail"))));
		JsonNode synced = json.readTree(mvc.perform(post("/api/v1/mail/sync").cookie(owner.cookie()))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
		assertThat(synced.path("added").asInt()).isEqualTo(1);
		JsonNode inbox = getJson(owner, "/api/v1/mail/messages?folder=INBOX");
		assertThat(inbox.path("total").asLong()).isEqualTo(1);
		assertThat(inbox.path("items").get(0).path("subject").asText()).isEqualTo("Only the new inbox");
		assertThat(inbox.toString()).doesNotContain("Appointment question").doesNotContain("jane.patient@example.com");
	}

	@Test
	void reconnectingTheSameGmailKeepsCopiedMail() throws Exception {
		connectGmail(owner, "sub-mail");
		fakeGmail("sub-mail");
		mvc.perform(post("/api/v1/mail/sync").cookie(owner.cookie())).andExpect(status().isOk());
		assertThat(getJson(owner, "/api/v1/mail/messages?folder=INBOX").path("total").asLong()).isEqualTo(1);

		connectGmail(owner, "sub-mail");
		assertThat(getJson(owner, "/api/v1/mail/status").path("mailboxes").get(0).path("email").asText())
				.isEqualTo("dana@practice.example");
		assertThat(getJson(owner, "/api/v1/mail/messages?folder=INBOX").path("total").asLong()).isEqualTo(1);
		assertThat(getJson(owner, "/api/v1/mail/messages?folder=INBOX").path("items").get(0).path("subject").asText())
				.isEqualTo("Appointment question");
	}

	@Test
	void calendarOnlyConnectionHasNoMailbox() throws Exception {
		connect(owner, "sub-cal");
		JsonNode status = getJson(owner, "/api/v1/mail/status");
		assertThat(status.path("mailboxes").size()).isZero();
		JsonNode google = status.path("providers").get(0);
		assertThat(google.path("accountConnected").asBoolean()).isTrue();
		assertThat(google.path("mailConnected").asBoolean()).isFalse();
	}

	private JsonNode sendJson(Person who, String message, int expect) throws Exception {
		var part = new MockMultipartFile("message", "", "application/json",
				message.getBytes(StandardCharsets.UTF_8));
		var file = new MockMultipartFile("files", "note.txt", "text/plain",
				"hello file".getBytes(StandardCharsets.UTF_8));
		var res = mvc.perform(multipart("/api/v1/mail/send").file(part).file(file).cookie(who.cookie())).andReturn().getResponse();
		assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(expect);
		String body = res.getContentAsString();
		return body.isBlank() ? null : json.readTree(body);
	}

	private static String decodeRaw(JsonNode req) {
		return new String(Base64.getUrlDecoder().decode(req.path("raw").asText()), StandardCharsets.UTF_8);
	}

	@Test
	void replyForwardAndNewEmailFollowPatientRules() throws Exception {
		Patient p = new Patient();
		p.setOrganizationId(org);
		p.setFullName("Jane Patient");
		p.setEmail("jane.patient@example.com");
		p = patients.saveAndFlush(p);
		Patient dnc = new Patient();
		dnc.setOrganizationId(org);
		dnc.setFullName("Nora Nocontact");
		dnc.setEmail("nora@example.com");
		dnc.setDoNotContact(true);
		patients.saveAndFlush(dnc);

		connectGmail(owner, "sub-send", GoogleClient.SCOPE_GMAIL_READ + " " + GoogleClient.SCOPE_GMAIL_SEND);
		fakeGmail("sub-send");
		String token = "ya29.access-sub-send";
		when(google.gmailGet(eq(token), startsWith("/users/me/messages/m1?format=metadata"))).thenReturn(json.readTree("""
				{"id":"m1","payload":{"headers":[{"name":"Message-ID","value":"<orig-1@mail.example>"},
				 {"name":"References","value":"<older@mail.example>"}]}}"""));
		when(google.gmailGet(eq(token), startsWith("/users/me/messages/m1/attachments/a1")))
				.thenReturn(json.readTree("{\"data\":\"" + b64("PDF-BYTES") + "\"}"));
		when(google.gmailPost(eq(token), eq("/users/me/messages/send"), any()))
				.thenReturn(json.readTree("{\"id\":\"sent-1\",\"threadId\":\"t1\"}"));
		mvc.perform(post("/api/v1/mail/sync").cookie(owner.cookie())).andExpect(status().isOk());

		JsonNode st = getJson(owner, "/api/v1/mail/status");
		assertThat(st.path("mailboxes").get(0).path("canSend").asBoolean()).isTrue();
		String m1 = getJson(owner, "/api/v1/mail/messages?folder=INBOX").path("items").get(0).path("id").asText();

		// Attachments: listed, downloaded, saved to the Vault.
		JsonNode atts = getJson(owner, "/api/v1/mail/messages/" + m1 + "/attachments");
		assertThat(atts).hasSize(1);
		assertThat(atts.get(0).path("name").asText()).isEqualTo("card.pdf");
		byte[] pdf = mvc.perform(get("/api/v1/mail/messages/" + m1 + "/attachments/download").param("key", "1").cookie(owner.cookie()))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
		assertThat(new String(pdf, StandardCharsets.UTF_8)).isEqualTo("PDF-BYTES");
		// The Vault keeps files on a staff or provider record: one has to be chosen for a patient's email.
		mvc.perform(post("/api/v1/mail/messages/" + m1 + "/attachments/vault").param("key", "1").cookie(owner.cookie()))
				.andExpect(status().isBadRequest());
		com.crm.crm_backend.operations.domain.StaffMember staff = new com.crm.crm_backend.operations.domain.StaffMember();
		staff.setOrganizationId(org);
		staff.setFirstName("Sam");
		staff.setLastName("Staff");
		staff.setJobTitle("Front desk");
		staff.setCategory("ADMIN");
		staff = staffMembers.saveAndFlush(staff);
		JsonNode staffFound = getJson(owner, "/api/v1/mail/records?q=sam&types=STAFF,PROVIDER");
		assertThat(staffFound.get(0).path("id").asText()).isEqualTo(staff.getId().toString());
		JsonNode saved = json.readTree(mvc.perform(post("/api/v1/mail/messages/" + m1 + "/attachments/vault").param("key", "1")
				.param("staffId", staff.getId().toString()).cookie(owner.cookie()))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
		assertThat(saved.path("name").asText()).isEqualTo("card.pdf");

		// The patient check before sending.
		JsonNode check = json.readTree(mvc.perform(post("/api/v1/mail/recipients/check").cookie(owner.cookie())
				.contentType(MediaType.APPLICATION_JSON).content("{\"to\":[\"Jane <jane.patient@example.com>\"],\"cc\":[\"nora@example.com\"]}"))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
		assertThat(check).hasSize(2);

		// No email consent: refused until the person ticks that the patient agreed.
		String reply = "{\"mode\":\"REPLY\",\"replyToId\":\"" + m1 + "\",\"to\":[\"Jane Patient <jane.patient@example.com>\"],"
				+ "\"subject\":\"Re: Appointment question\",\"body\":\"Friday works.\",\"patientAgreed\":%s}";
		JsonNode refused = sendJson(owner, reply.formatted("false"), 400);
		assertThat(refused.path("message").asText()).contains("no email consent");
		sendJson(owner, reply.formatted("true"), 200);
		ArgumentCaptor<JsonNode> req = ArgumentCaptor.forClass(JsonNode.class);
		verify(google, atLeastOnce()).gmailPost(eq(token), eq("/users/me/messages/send"), req.capture());
		JsonNode first = req.getAllValues().get(0);
		assertThat(first.path("threadId").asText()).isEqualTo("t1");
		String mime = decodeRaw(first);
		assertThat(mime).contains("To: jane.patient@example.com");
		assertThat(mime).contains("In-Reply-To: <orig-1@mail.example>");
		assertThat(mime).contains("References: <older@mail.example> <orig-1@mail.example>");
		assertThat(mime).contains("Friday works.").contains("note.txt");
		assertThat(activities.findByOrganizationIdAndPatientIdOrderByOccurredAtDesc(org, p.getId()))
				.extracting(Activity::getSubject).contains("Emailed without consent on file");

		// Do not contact always blocks.
		JsonNode blocked = sendJson(owner, "{\"mode\":\"NEW\",\"to\":[\"nora@example.com\"],\"subject\":\"Hi\",\"body\":\"x\"}", 400);
		assertThat(blocked.path("message").asText()).contains("do not contact");

		// Bad address.
		sendJson(owner, "{\"mode\":\"NEW\",\"to\":[\"not an address\"],\"subject\":\"Hi\",\"body\":\"x\"}", 400);

		// Forward carries the original attachment and has no thread headers.
		sendJson(owner, "{\"mode\":\"FORWARD\",\"replyToId\":\"" + m1 + "\",\"to\":[\"bo@unknown-vendor.example\"],"
				+ "\"subject\":\"Fwd: Appointment question\",\"body\":\"FYI\"}", 200);
		verify(google, atLeastOnce()).gmailPost(eq(token), eq("/users/me/messages/send"), req.capture());
		JsonNode fwd = req.getAllValues().get(req.getAllValues().size() - 1);
		assertThat(fwd.has("threadId")).isFalse();
		assertThat(decodeRaw(fwd)).contains("card.pdf").contains("note.txt").doesNotContain("In-Reply-To");

		// Someone else cannot answer the owner's email.
		Person colleague = person(org, "ADMIN");
		sendJson(colleague, reply.formatted("true"), 404);
	}

	@Test
	void readOnlyMailboxCannotSend() throws Exception {
		connectGmail(owner, "sub-ro");
		fakeGmail("sub-ro");
		mvc.perform(post("/api/v1/mail/sync").cookie(owner.cookie())).andExpect(status().isOk());
		assertThat(getJson(owner, "/api/v1/mail/status").path("mailboxes").get(0).path("canSend").asBoolean()).isFalse();
		JsonNode r = sendJson(owner, "{\"mode\":\"NEW\",\"to\":[\"x@example.com\"],\"subject\":\"Hi\",\"body\":\"x\"}", 409);
		assertThat(r.path("message").asText()).contains("Allow sending");
	}

	@Test
	void googleSpeedLimitKeepsWhatWasReadAndTheRestComesNextTime() throws Exception {
		connectGmail(owner, "sub-slow");
		fakeGmail("sub-slow");
		// Google refuses the second message: over the per-minute limit.
		when(google.gmailGet(eq("ya29.access-sub-slow"), startsWith("/users/me/messages/m2")))
				.thenThrow(new com.crm.crm_backend.calendar.application.GoogleClient.GoogleApiException(403,
						"Quota exceeded for quota metric 'Total Query Cost' and limit 'Units per minute per user'", "rateLimitExceeded"));
		JsonNode first = json.readTree(mvc.perform(post("/api/v1/mail/sync").cookie(owner.cookie()))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
		assertThat(first.path("added").asInt()).isEqualTo(1);
		assertThat(first.path("errors")).isEmpty();
		assertThat(first.path("status").path("mailboxes").get(0).path("syncStatus").asText()).isEqualTo("OK");

		// A minute later Google allows it again: the rest comes in, nothing twice.
		fakeGmail("sub-slow");
		JsonNode second = json.readTree(mvc.perform(post("/api/v1/mail/sync").cookie(owner.cookie()))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
		assertThat(second.path("added").asInt()).isEqualTo(1);
		assertThat(getJson(owner, "/api/v1/mail/messages?folder=INBOX").path("total").asLong()
				+ getJson(owner, "/api/v1/mail/messages?folder=SENT").path("total").asLong()).isEqualTo(2);

		// Refused on the very first message: a plain message, not Google's text.
		when(google.gmailGet(eq("ya29.access-sub-slow"), startsWith("/users/me/messages?")))
				.thenThrow(new com.crm.crm_backend.calendar.application.GoogleClient.GoogleApiException(429, "Too many requests", "rateLimitExceeded"));
		JsonNode third = json.readTree(mvc.perform(post("/api/v1/mail/sync").cookie(owner.cookie()))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
		assertThat(third.path("errors").get(0).asText()).contains("limiting how fast");
	}
}
