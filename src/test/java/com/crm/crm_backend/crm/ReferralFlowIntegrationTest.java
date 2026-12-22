package com.crm.crm_backend.crm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.crm.application.FaxOutbox;
import com.crm.crm_backend.crm.application.ReferralReminders;
import com.crm.crm_backend.crm.application.RingCentralClient.FaxFile;
import com.crm.crm_backend.crm.application.RingCentralClient.RcApiException;
import com.crm.crm_backend.crm.application.RingCentralTokens;
import com.crm.crm_backend.identity.domain.User;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;

import jakarta.servlet.http.Cookie;

/** Outgoing and incoming referrals end to end over HTTP. Only the calls to RingCentral are faked. */
@AutoConfigureMockMvc
@TestPropertySource(properties = { "ringcentral.enabled=true", "ringcentral.client-id=test-id", "ringcentral.client-secret=test-secret",
		"ringcentral.sync-interval-ms=3600000" })
class ReferralFlowIntegrationTest extends BillingIntegrationTestBase {

	@MockitoBean
	RingCentralTokens tokens;

	@Autowired
	MockMvc mvc;
	@Autowired
	ObjectMapper json;
	@Autowired
	JdbcTemplate jdbc;
	@Autowired
	FaxOutbox outbox;
	@Autowired
	ReferralReminders reminders;
	@Autowired
	PasswordEncoder encoder;

	UUID org;
	Cookie owner;
	UUID partner;

	@BeforeEach
	void setUp() throws Exception {
		reset(tokens);
		// Leftovers of other tests must not be sent by this test's ticks
		jdbc.update("UPDATE crm_faxes SET next_check_at = NULL WHERE next_check_at IS NOT NULL");
		org = practice(1).getId();
		owner = memberSession(org, "OWNER");
		connectRingCentral();
		partner = id(ok(post("/api/v1/crm/referral-partners"), "{\"name\":\"Heart Center\",\"specialty\":\"Cardiology\"}"));
	}

	/* ── helpers ─────────────────────────────────────────────────────── */

	void connectRingCentral() {
		UUID user = jdbc.queryForObject("SELECT user_id FROM memberships WHERE organization_id = ? LIMIT 1", UUID.class, org);
		jdbc.update("INSERT INTO crm_rc_connections (id, organization_id, user_id, access_token_enc) VALUES (?, ?, ?, 'x')", UUID.randomUUID(), org, user);
	}

	MockHttpServletResponse call(Cookie who, MockHttpServletRequestBuilder req, String body) throws Exception {
		req.cookie(who);
		if (body != null) {
			req.contentType(MediaType.APPLICATION_JSON).content(body);
		}
		return mvc.perform(req).andReturn().getResponse();
	}

	JsonNode ok(MockHttpServletRequestBuilder req, String body) throws Exception {
		MockHttpServletResponse r = call(owner, req, body);
		assertThat(r.getStatus()).as(r.getContentAsString()).isBetween(200, 299);
		return r.getContentAsString().isEmpty() ? null : json.readTree(r.getContentAsString());
	}

	void refused(int status, MockHttpServletRequestBuilder req, String body) throws Exception {
		MockHttpServletResponse r = call(owner, req, body);
		assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(status);
	}

	static UUID id(JsonNode n) {
		return UUID.fromString(n.path("id").asText());
	}

	static String url(UUID id, String rest) {
		return "/api/v1/crm/referrals/" + id + rest;
	}

	JsonNode step(UUID id, String step, String body) throws Exception {
		return ok(post(url(id, "/steps/" + step)), body);
	}

	JsonNode outgoing(String extra) throws Exception {
		UUID patient = id(ok(post("/api/v1/crm/patients"), "{\"firstName\":\"Maria\",\"lastName\":\"Lopez\",\"phone\":\"512555%04d\"}"
				.formatted((int) (Math.random() * 10000))));
		return ok(post("/api/v1/crm/referrals"), """
				{"patientId":"%s","direction":"OUTBOUND","referralPartnerId":"%s","serviceRequested":"Cardiology consult","reason":"Chest pain"%s}
				""".formatted(patient, partner, extra));
	}

	JsonNode incoming() throws Exception {
		return ok(post("/api/v1/crm/referrals"), """
				{"patientFirstName":"Omar","patientLastName":"Reed%s","patientPhone":"512556%04d","direction":"INBOUND",
				 "referralPartnerId":"%s","serviceRequested":"New patient visit","officeFax":"(512) 555-0188"}
				""".formatted(UUID.randomUUID().toString().substring(0, 4), (int) (Math.random() * 10000), partner));
	}

	String status(UUID id) throws Exception {
		return ok(get(url(id, "")), null).path("status").asText();
	}

	static MockMultipartFile pdf(String name) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		com.lowagie.text.Document d = new com.lowagie.text.Document();
		com.lowagie.text.pdf.PdfWriter.getInstance(d, out);
		d.open();
		d.add(new com.lowagie.text.Paragraph("Report text"));
		d.close();
		return new MockMultipartFile("file", name, "application/pdf", out.toByteArray());
	}

	void ringCentralAccepts(String faxId) {
		when(tokens.fax(any(), anyString(), any())).thenReturn(json.createObjectNode().put("id", faxId));
	}

	void ringCentralReports(String status, String error) throws Exception {
		when(tokens.call(any(), eq("GET"), anyString(), any())).thenReturn(json.readTree(
				"{\"to\":[{\"messageStatus\":\"" + status + "\"" + (error == null ? "" : ",\"faxErrorCode\":\"" + error + "\"") + "}]}"));
	}

	/** Runs the sender now instead of waiting for the next check time. */
	void tick() {
		jdbc.update("UPDATE crm_faxes SET next_check_at = NOW() - INTERVAL '1 second' WHERE organization_id = ? AND status IN ('QUEUED','SENDING')", org);
		outbox.tick();
	}

	static final String SEND = "{\"faxNumber\":\"(512) 555-0142\",\"numberChecked\":true,\"note\":\"Please see soon\"}";

	JsonNode delivered() throws Exception {
		JsonNode r = outgoing("");
		ringCentralAccepts("rc-1");
		ringCentralReports("Sent", null);
		step(id(r), "send", SEND);
		tick();
		tick();
		assertThat(status(id(r))).isEqualTo("DELIVERED");
		return r;
	}

	/* ── outgoing ────────────────────────────────────────────────────── */

	@Test
	void outgoingReferralFromDraftToClosed() throws Exception {
		JsonNode created = outgoing("");
		UUID id = id(created);
		assertThat(created.path("status").asText()).isEqualTo("DRAFT");
		assertThat(created.path("nextStep").asText()).isEqualTo("Send the referral");

		ok(multipart(url(id, "/documents")).file(pdf("note.pdf")).param("documentType", "Last visit note"), null);
		JsonNode detail = ok(get(url(id, "/detail")), null);
		assertThat(detail.path("requiredDocuments").toString()).contains("ECG");
		assertThat(detail.path("documents")).hasSize(1);
		assertThat(detail.path("canFax").asBoolean()).isTrue();

		refused(400, post(url(id, "/steps/send")), "{\"faxNumber\":\"(512) 555-0142\",\"numberChecked\":false}");
		refused(400, post(url(id, "/steps/send")), "{\"faxNumber\":\"555-0142\",\"numberChecked\":true}");
		refused(409, post(url(id, "/steps/answer")), "{\"status\":\"ACCEPTED\",\"source\":\"STAFF_CALL\"}");

		ringCentralAccepts("rc-9");
		ringCentralReports("Queued", null);
		step(id, "send", SEND);
		assertThat(status(id)).isEqualTo("SENT");
		tick();
		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<FaxFile>> files = ArgumentCaptor.forClass(List.class);
		verify(tokens).fax(any(), eq("+15125550142"), files.capture());
		PdfReader sent = new PdfReader(files.getValue().get(0).data());
		String cover = new PdfTextExtractor(sent).getTextFromPage(1);
		assertThat(cover).contains("Heart Center").doesNotContain("Lopez").doesNotContain("Chest pain");
		assertThat(sent.getNumberOfPages()).isGreaterThanOrEqualTo(3);

		tick();
		assertThat(status(id)).isEqualTo("SENT");
		ringCentralReports("Sent", null);
		tick();
		assertThat(status(id)).isEqualTo("DELIVERED");

		refused(400, post(url(id, "/steps/answer")), "{\"status\":\"ACCEPTED\"}");
		step(id, "answer", "{\"status\":\"ACCEPTED\",\"source\":\"STAFF_CALL\"}");
		refused(400, post(url(id, "/steps/answer")), "{\"status\":\"SCHEDULED\",\"source\":\"STAFF_CALL\"}");
		step(id, "answer", "{\"status\":\"SCHEDULED\",\"source\":\"RETURNED_FAX\",\"appointmentAt\":\"2027-01-20T15:00:00Z\",\"timeZone\":\"America/Chicago\"}");
		step(id, "answer", "{\"status\":\"SEEN\",\"source\":\"PATIENT\"}");
		step(id, "ask-report", "{\"faxNumber\":\"(512) 555-0142\",\"numberChecked\":true}");
		assertThat(ok(get(url(id, "")), null).path("nextStep").asText()).isEqualTo("Report asked for");

		JsonNode reported = ok(multipart(url(id, "/report")).file(pdf("report.pdf")), null);
		assertThat(reported.path("status").asText()).isEqualTo("REPORT_RECEIVED");
		assertThat(step(id, "review", "{}").path("status").asText()).isEqualTo("COMPLETED");
		refused(409, post(url(id, "/steps/cancel")), "{\"reason\":\"Other\"}");

		String history = ok(get(url(id, "/detail")), null).path("history").toString();
		assertThat(history).contains("January 20, 2027 at 9:00 AM").contains("Fax delivered").contains("Please see soon");
		List<String> steps = jdbc.queryForList("SELECT to_status FROM crm_referral_events WHERE referral_id = ? ORDER BY created_at", String.class, id);
		assertThat(steps).containsExactly("DRAFT", "SENT", "DELIVERED", "ACCEPTED", "SCHEDULED", "SEEN", "REPORT_RECEIVED", "COMPLETED");
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_tasks WHERE referral_id = ? AND status::text NOT IN ('COMPLETED','DONE') AND title LIKE 'Referral:%'",
				Integer.class, id)).isZero();
	}

	@Test
	void busyLineIsTriedThreeTimesThenFailsWithATask() throws Exception {
		UUID id = id(outgoing(""));
		ringCentralAccepts("rc-2");
		ringCentralReports("SendingFailed", "LineBusy");
		step(id, "send", SEND);
		for (int i = 0; i < 3; i++) {
			assertThat(status(id)).isEqualTo("SENT");
			tick(); // send
			tick(); // busy
		}
		assertThat(status(id)).isEqualTo("FAX_FAILED");
		JsonNode fax = ok(get(url(id, "/detail")), null).path("faxes").path(0);
		assertThat(fax.path("errorText").asText()).isEqualTo("The line was busy. Tried 3 times.");
		assertThat(tasks(id)).anyMatch(t -> t.contains("failed, check the number"));

		ringCentralReports("Sent", null);
		step(id, "send", SEND);
		tick();
		tick();
		assertThat(status(id)).isEqualTo("DELIVERED");
	}

	@Test
	void missingFaxPermissionIsExplained() throws Exception {
		UUID id = id(outgoing(""));
		when(tokens.fax(any(), anyString(), any())).thenThrow(new RcApiException(403, "no", "CMN-401", json.createObjectNode()));
		step(id, "send", SEND);
		tick();
		assertThat(status(id)).isEqualTo("FAX_FAILED");
		assertThat(ok(get(url(id, "/detail")), null).path("faxes").path(0).path("errorText").asText()).contains("Faxes permission");
	}

	@Test
	void nothingIsSentWithoutRingCentral() throws Exception {
		jdbc.update("DELETE FROM crm_rc_connections WHERE organization_id = ?", org);
		UUID id = id(outgoing(""));
		refused(409, post(url(id, "/steps/send")), SEND);
		assertThat(status(id)).isEqualTo("DRAFT");
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_faxes WHERE referral_id = ?", Integer.class, id)).isZero();
		step(id, "sent-another-way", "{\"how\":\"PORTAL\"}");
		assertThat(status(id)).isEqualTo("SENT");
		step(id, "answer", "{\"status\":\"ACCEPTED\",\"source\":\"STAFF_CALL\"}");
		tick();
		verify(tokens, never()).fax(any(), any(), any());
	}

	UUID patientWith(String insurance) throws Exception {
		return id(ok(post("/api/v1/crm/patients"), "{\"firstName\":\"Ines\",\"lastName\":\"Cole\",\"phone\":\"512557%04d\"%s}"
				.formatted((int) (Math.random() * 10000), insurance)));
	}

	JsonNode refer(UUID patient, String direction, String insurance) throws Exception {
		return ok(post("/api/v1/crm/referrals"), """
				{"patientId":"%s","direction":"%s","referralPartnerId":"%s","serviceRequested":"Cardiology consult","reason":"Chest pain"%s}
				""".formatted(patient, direction, partner, insurance));
	}

	void onFile(UUID patient, String payer, String member) throws Exception {
		JsonNode p = ok(get("/api/v1/crm/patients/" + patient), null);
		assertThat(p.path("insurancePayer").asText(null)).isEqualTo(payer);
		assertThat(p.path("insuranceMemberId").asText(null)).isEqualTo(member);
	}

	@Test
	void typedInsuranceFillsOnlyAnEmptyPatientRecord() throws Exception {
		String aetna = ",\"insurancePayer\":\"Aetna\",\"memberId\":\"W1\"";
		UUID empty = patientWith("");
		refer(empty, "INBOUND", aetna);
		onFile(empty, null, null);
		refer(empty, "OUTBOUND", aetna);
		onFile(empty, "Aetna", "W1");
		refer(empty, "OUTBOUND", ",\"insurancePayer\":\"Cigna\",\"memberId\":\"C9\"");
		onFile(empty, "Aetna", "W1");

		UUID noMember = patientWith(",\"insurancePayer\":\"Aetna\"");
		refer(noMember, "OUTBOUND", ",\"insurancePayer\":\"Cigna\",\"memberId\":\"C9\"");
		onFile(noMember, "Aetna", null);
		refer(noMember, "OUTBOUND", aetna);
		onFile(noMember, "Aetna", "W1");

		UUID selfPay = patientWith(",\"coverageType\":\"SELF_PAY\"");
		refer(selfPay, "OUTBOUND", aetna);
		onFile(selfPay, null, null);

		UUID later = patientWith("");
		UUID draft = id(refer(later, "OUTBOUND", ""));
		ok(put(url(draft, "")), """
				{"patientId":"%s","direction":"OUTBOUND","referralPartnerId":"%s","serviceRequested":"Cardiology consult","reason":"Chest pain"%s}
				""".formatted(later, partner, aetna));
		onFile(later, "Aetna", "W1");
	}

	@Test
	void memberIdOnFileIsOnlyUsedWithItsOwnInsurance() throws Exception {
		UUID patient = patientWith(",\"insurancePayer\":\"Aetna\",\"insuranceMemberId\":\"W1\"");
		assertThat(refer(patient, "OUTBOUND", "").path("memberId").asText()).isEqualTo("W1");
		assertThat(refer(patient, "OUTBOUND", ",\"insurancePayer\":\"Cigna\"").path("memberId").isNull()).isTrue();
	}

	@Test
	void declinedReferralGoesToAnotherOfficeWithItsDocuments() throws Exception {
		UUID id = id(outgoing(",\"priority\":\"URGENT\",\"memberId\":\"M-77\""));
		ok(multipart(url(id, "/documents")).file(pdf("note.pdf")).param("documentType", "Last visit note"), null);
		ringCentralAccepts("rc-3");
		ringCentralReports("Sent", null);
		step(id, "send", SEND);
		assertThat(tasks(id)).anyMatch(t -> t.startsWith("Urgent referral: call Heart Center"));
		tick();
		tick();
		refused(400, post(url(id, "/steps/answer")), "{\"status\":\"DECLINED\",\"source\":\"STAFF_CALL\"}");
		JsonNode declined = step(id, "answer", "{\"status\":\"DECLINED\",\"source\":\"STAFF_CALL\",\"reason\":\"Insurance not accepted\"}");
		assertThat(declined.path("open").asBoolean()).isTrue();

		UUID other = id(ok(post("/api/v1/crm/referral-partners"), "{\"name\":\"City Cardiology\"}"));
		refused(400, post(url(id, "/resend")), "{\"partnerId\":\"" + partner + "\"}");
		JsonNode copy = ok(post(url(id, "/resend")), "{\"partnerId\":\"" + other + "\"}");
		assertThat(copy.path("status").asText()).isEqualTo("DRAFT");
		assertThat(copy.path("memberId").asText()).isEqualTo("M-77");
		assertThat(copy.path("officeFax").isNull()).isTrue();
		assertThat(ok(get(url(id(copy), "/detail")), null).path("documents")).hasSize(1);
		assertThat(status(id)).isEqualTo("COMPLETED");

		JsonNode board = ok(get("/api/v1/crm/referrals/dashboard"), null);
		assertThat(board.path("declineReasons").path(0).path("reason").asText()).isEqualTo("Insurance not accepted");
	}

	/* ── incoming ────────────────────────────────────────────────────── */

	@Test
	void incomingReferralClosesOnlyWhenTheReportIsDelivered() throws Exception {
		UUID id = id(incoming());
		assertThat(status(id)).isEqualTo("RECEIVED");
		ringCentralAccepts("rc-4");
		ringCentralReports("Sent", null);
		step(id, "accept", "{\"tellOffice\":true,\"how\":\"FAX\",\"faxNumber\":\"(512) 555-0166\",\"numberChecked\":true}");
		assertThat(status(id)).isEqualTo("INSURANCE_VERIFICATION");
		assertThat(jdbc.queryForObject("SELECT purpose FROM crm_faxes WHERE referral_id = ?", String.class, id)).isEqualTo("STATUS");
		// The letter goes to the number staff just checked, and it stays on the referral
		assertThat(jdbc.queryForObject("SELECT fax_number FROM crm_faxes WHERE referral_id = ?", String.class, id)).contains("0166");
		assertThat(jdbc.queryForObject("SELECT office_fax FROM crm_referrals WHERE id = ?", String.class, id)).contains("0166");

		step(id, "insurance", "{\"insuranceStatus\":\"INACTIVE\",\"authorizationStatus\":\"NOT_NEEDED\"}");
		assertThat(status(id)).isEqualTo("INSURANCE_VERIFICATION");
		step(id, "insurance", "{\"insuranceStatus\":\"ACTIVE\",\"authorizationStatus\":\"REQUESTED\"}");
		assertThat(status(id)).isEqualTo("AUTHORIZATION_PENDING");
		step(id, "insurance", "{\"insuranceStatus\":\"ACTIVE\",\"authorizationStatus\":\"APPROVED\",\"authorizationNumber\":\"A1\"}");
		assertThat(status(id)).isEqualTo("CONTACTING_PATIENT");
		assertThat(step(id, "no-answer", "{}").path("nextStep").asText()).startsWith("1 call made");

		String at = Instant.now().plus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS).toString();
		refused(400, post(url(id, "/steps/schedule")), "{\"appointmentAt\":\"2020-01-01T10:00:00Z\"}");
		step(id, "schedule", "{\"appointmentAt\":\"" + at + "\",\"providerName\":\"Dr. Kim\"}");
		JsonNode r = ok(get(url(id, "")), null);
		assertThat(r.path("status").asText()).isEqualTo("SCHEDULED");
		assertThat(r.path("appointmentProvider").asText()).isEqualTo("Dr. Kim");
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_appointments WHERE referral_id = ?", Integer.class, id)).isEqualTo(1);

		step(id, "no-show", "{}");
		assertThat(status(id)).isEqualTo("NO_SHOW");
		step(id, "schedule", "{\"appointmentAt\":\"" + at + "\"}");
		step(id, "seen", "{}");
		assertThat(status(id)).isEqualTo("SEEN");
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_appointments WHERE referral_id = ? AND status::text = 'COMPLETED'", Integer.class, id)).isEqualTo(1);

		ok(multipart(url(id, "/send-report")).file(pdf("visit.pdf")).param("faxNumber", "(512) 555-0188").param("numberChecked", "true"), null);
		assertThat(status(id)).isEqualTo("SEEN");
		MockHttpServletResponse twice = call(owner, multipart(url(id, "/send-report")).file(pdf("visit.pdf"))
				.param("faxNumber", "(512) 555-0188").param("numberChecked", "true"), null);
		assertThat(twice.getStatus()).isEqualTo(409);
		tick();
		tick();
		assertThat(status(id)).isEqualTo("COMPLETED");
	}

	@Test
	void cancelledAppointmentSendsTheReferralBackToCalling() throws Exception {
		UUID id = id(incoming());
		step(id, "accept", "{}");
		step(id, "insurance", "{\"insuranceStatus\":\"ACTIVE\",\"authorizationStatus\":\"NOT_NEEDED\"}");
		step(id, "schedule", "{\"appointmentAt\":\"" + Instant.now().plus(2, ChronoUnit.DAYS) + "\"}");
		UUID appt = jdbc.queryForObject("SELECT id FROM crm_appointments WHERE referral_id = ?", UUID.class, id);
		ok(patch("/api/v1/crm/appointments/" + appt + "/status"), "{\"status\":\"CANCELLED\",\"reason\":\"Patient asked\"}");
		JsonNode r = ok(get(url(id, "")), null);
		assertThat(r.path("status").asText()).isEqualTo("CONTACTING_PATIENT");
		assertThat(r.path("appointmentAt").isNull()).isTrue();
	}

	/* ── the lead follows its incoming referral ──────────────────────── */

	JsonNode person(UUID patient) throws Exception {
		return ok(get("/api/v1/crm/patients/" + patient), null);
	}

	UUID patientOf(JsonNode referral) {
		return UUID.fromString(referral.path("patientId").asText());
	}

	JsonNode incomingFor(UUID patient) throws Exception {
		return ok(post("/api/v1/crm/referrals"), """
				{"patientId":"%s","direction":"INBOUND","referralPartnerId":"%s","serviceRequested":"New patient visit"}
				""".formatted(patient, partner));
	}

	void calling(UUID referral) throws Exception {
		step(referral, "accept", "{}");
		step(referral, "insurance", "{\"insuranceStatus\":\"ACTIVE\",\"authorizationStatus\":\"NOT_NEEDED\"}");
		assertThat(status(referral)).isEqualTo("CONTACTING_PATIENT");
	}

	static final String BOOK = "{\"appointmentAt\":\"" + Instant.now().plus(4, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS) + "\"}";

	@Test
	void theLeadFollowsItsReferralAndBecomesAPatientWhenSeen() throws Exception {
		JsonNode r = incoming();
		UUID id = id(r);
		UUID patient = patientOf(r);
		JsonNode lead = person(patient);
		assertThat(lead.path("lifecycleStage").asText()).isEqualTo("LEAD");
		assertThat(lead.path("leadStatus").asText()).isEqualTo("NEW");
		assertThat(lead.path("referral").path("id").asText()).isEqualTo(id.toString());
		assertThat(lead.path("referral").path("from").asText()).isEqualTo("Heart Center");
		// The list has the same link
		JsonNode list = ok(get("/api/v1/crm/patients?lifecycle=LEAD&source=Referral"), null);
		assertThat(list).anySatisfy(x -> assertThat(x.path("referral").path("id").asText()).isEqualTo(id.toString()));

		calling(id);
		assertThat(person(patient).path("leadStatus").asText()).isEqualTo("ATTEMPTING_CONTACT");
		step(id, "schedule", BOOK);
		assertThat(person(patient).path("leadStatus").asText()).isEqualTo("APPOINTMENT_SCHEDULED");
		// A cancelled visit sends the referral back to calling, the lead does not move back
		UUID appt = jdbc.queryForObject("SELECT id FROM crm_appointments WHERE referral_id = ?", UUID.class, id);
		ok(patch("/api/v1/crm/appointments/" + appt + "/status"), "{\"status\":\"CANCELLED\",\"reason\":\"Patient asked\"}");
		assertThat(status(id)).isEqualTo("CONTACTING_PATIENT");
		assertThat(person(patient).path("leadStatus").asText()).isEqualTo("APPOINTMENT_SCHEDULED");

		step(id, "schedule", BOOK);
		step(id, "seen", "{}");
		JsonNode now = person(patient);
		assertThat(now.path("lifecycleStage").asText()).isEqualTo("PATIENT");
		assertThat(now.path("leadStatus").asText()).isEqualTo("CONVERTED");
		assertThat(now.path("convertedAt").isNull()).isFalse();
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_activities WHERE patient_id = ? AND subject LIKE 'Converted to patient%'", Integer.class, patient)).isEqualTo(1);

		// A patient stays a patient, whatever happens to the next referral
		UUID next = id(incomingFor(patient));
		step(next, "decline", "{\"reason\":\"Outside our specialty\"}");
		assertThat(person(patient).path("lifecycleStage").asText()).isEqualTo("PATIENT");
		assertThat(person(patient).path("leadStatus").asText()).isEqualTo("CONVERTED");
	}

	@Test
	void aLeadClosesWithItsLastReferralOnly() throws Exception {
		JsonNode r = incoming();
		UUID patient = patientOf(r);
		UUID second = id(incomingFor(patient));
		step(id(r), "decline", "{\"reason\":\"Insurance not accepted\"}");
		assertThat(person(patient).path("leadStatus").asText()).isEqualTo("NEW");
		step(second, "decline", "{\"reason\":\"Could not reach patient\"}");
		JsonNode closed = person(patient);
		assertThat(closed.path("leadStatus").asText()).isEqualTo("LOST");
		assertThat(closed.path("lostReason").asText()).isEqualTo("Could not reach patient");

		// A booked visit keeps the lead open
		JsonNode booked = incoming();
		ok(post("/api/v1/crm/appointments"), """
				{"patientId":"%s","title":"First visit","appointmentType":"NEW_PATIENT","visitMode":"IN_PERSON","status":"SCHEDULED","startsAt":"%s","durationMinutes":30}
				""".formatted(patientOf(booked), Instant.now().plus(6, ChronoUnit.DAYS)));
		step(id(booked), "decline", "{\"reason\":\"Other\"}");
		assertThat(person(patientOf(booked)).path("leadStatus").asText()).isEqualTo("APPOINTMENT_SCHEDULED");

		// So does another way they found us, and an outgoing referral never touches a lead
		UUID caller = id(ok(post("/api/v1/crm/patients"), "{\"firstName\":\"Nina\",\"lastName\":\"Caller\",\"phone\":\"5125571234\",\"source\":\"Phone call\"}"));
		UUID theirs = id(incomingFor(caller));
		assertThat(ok(get("/api/v1/crm/patients?lifecycle=LEAD&source=Referral"), null)).anySatisfy(x -> assertThat(x.path("id").asText()).isEqualTo(caller.toString()));
		step(theirs, "decline", "{\"reason\":\"Other\"}");
		assertThat(person(caller).path("leadStatus").asText()).isEqualTo("NEW");
		JsonNode out = outgoing("");
		step(id(out), "cancel", "{\"reason\":\"Created by mistake\"}");
		assertThat(person(patientOf(out)).path("leadStatus").asText()).isEqualTo("NEW");
		assertThat(person(patientOf(out)).path("referral").isNull()).isTrue();
	}

	/* ── reminders, files, security ──────────────────────────────────── */

	@Test
	void lateReferralGetsOneReminderPerDueDate() throws Exception {
		UUID id = id(outgoing(""));
		jdbc.update("UPDATE crm_referrals SET due_on = CURRENT_DATE - 1 WHERE id = ?", id);
		reminders.run();
		reminders.run();
		assertThat(tasks(id)).filteredOn(t -> t.contains("Send the referral")).hasSize(1);
		JsonNode board = ok(get("/api/v1/crm/referrals/dashboard"), null);
		assertThat(board.path("attention").path(0).path("id").asText()).isEqualTo(id.toString());
	}

	@Test
	void faxScansBecomePagesAndBadFilesAreRefused() throws Exception {
		UUID id = id(outgoing(""));
		ByteArrayOutputStream tiff = new ByteArrayOutputStream();
		ImageIO.write(new BufferedImage(400, 500, BufferedImage.TYPE_BYTE_BINARY), "tiff", tiff);
		ok(multipart(url(id, "/documents")).file(new MockMultipartFile("file", "scan.tif", "image/tiff", tiff.toByteArray())), null);
		MockHttpServletResponse preview = call(owner, get(url(id, "/preview")), null);
		assertThat(preview.getContentType()).isEqualTo("application/pdf");
		assertThat(new PdfReader(preview.getContentAsByteArray()).getNumberOfPages()).isGreaterThanOrEqualTo(3);

		refused(400, multipart(url(id, "/documents")).file(new MockMultipartFile("file", "x.pdf", "application/pdf", "hello".getBytes())), null);
		refused(400, multipart(url(id, "/documents")).file(new MockMultipartFile("file", "x.html", "text/html", "<b>".getBytes())), null);
		String doc = ok(get(url(id, "/detail")), null).path("documents").path(0).path("id").asText();
		assertThat(ok(delete(url(id, "/documents/" + doc)), null).path("documents")).isEmpty();
	}

	@Test
	void anotherPracticeSeesAndChangesNothing() throws Exception {
		UUID id = id(delivered());
		ok(multipart(url(id, "/documents")).file(pdf("note.pdf")), null);
		String doc = ok(get(url(id, "/detail")), null).path("documents").path(0).path("id").asText();
		UUID fax = jdbc.queryForObject("SELECT id FROM crm_faxes WHERE referral_id = ?", UUID.class, id);
		Cookie stranger = memberSession(practice(1).getId(), "OWNER");
		for (MockHttpServletRequestBuilder req : List.of(get(url(id, "")), get(url(id, "/detail")), get(url(id, "/timeline")), get(url(id, "/preview")),
				get(url(id, "/documents/" + doc + "/file")), delete(url(id, "/documents/" + doc)), get("/api/v1/crm/phone/faxes/" + fax + "/document"))) {
			assertThat(call(stranger, req, null).getStatus()).isEqualTo(404);
		}
		assertThat(call(stranger, post(url(id, "/steps/answer")), "{\"status\":\"ACCEPTED\",\"source\":\"STAFF_CALL\"}").getStatus()).isEqualTo(404);
		assertThat(call(stranger, post(url(id, "/resend")), "{\"partnerId\":\"" + partner + "\"}").getStatus()).isEqualTo(404);
		assertThat(call(stranger, get(url(id, "/access-log")), null).getContentAsString()).isEqualTo("[]");
		assertThat(status(id)).isEqualTo("DELIVERED");
	}

	@Test
	void accessLogIsForAdminsAndCannotBeChanged() throws Exception {
		UUID id = id(delivered());
		ok(get(url(id, "/detail")), null);
		JsonNode log = ok(get(url(id, "/access-log")), null);
		assertThat(log.toString()).contains("\"VIEW\"").contains("\"SEND\"").contains("\"CREATE\"").contains("OWNER Tester");
		assertThat(call(memberSession(org, "FRONT"), get(url(id, "/access-log")), null).getStatus()).isEqualTo(403);
		assertThat(call(memberSession(org, "FRONT"), put("/api/v1/crm/referrals/times"),
				"{\"answerDays\":1,\"scheduleDays\":1,\"reportDays\":1,\"newDays\":1}").getStatus()).isEqualTo(403);
		assertThatThrownBy(() -> jdbc.update("UPDATE crm_access_log SET detail = 'x' WHERE referral_id = ?", id)).hasMessageContaining("cannot be changed");
	}

	@Test
	void fiveWrongPasswordsPauseSignIn() throws Exception {
		User u = new User();
		u.setEmail("limit-" + UUID.randomUUID() + "@example.test");
		u.setPasswordHash(encoder.encode("Right-Password-1"));
		u.setFullName("Limit Tester");
		u.setEmailVerified(true);
		u = userRepository.saveAndFlush(u);
		for (String email : List.of(u.getEmail(), "nobody-" + UUID.randomUUID() + "@example.test")) {
			for (int i = 0; i < 5; i++) {
				assertThat(login(email, "wrong-password").getStatus()).isEqualTo(401);
			}
			assertThat(login(email, "Right-Password-1").getStatus()).isEqualTo(429);
		}
	}

	MockHttpServletResponse login(String email, String password) throws Exception {
		return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}")).andReturn().getResponse();
	}

	List<String> tasks(UUID referralId) {
		return jdbc.queryForList("SELECT title FROM crm_tasks WHERE referral_id = ?", String.class, referralId);
	}

	@Test
	void listColumnsCanBeSavedAndRequiredDocumentsAreListed() throws Exception {
		for (String key : List.of("referrals-outgoing", "referrals-incoming")) {
			ok(get("/api/v1/table-layouts/" + key), null);
		}
		JsonNode docs = ok(get("/api/v1/crm/referrals/required-documents?specialty=Cardiology&service=Consult"), null);
		assertThat(docs.isArray()).isTrue();
		assertThat(docs.size()).isPositive();
	}
}
