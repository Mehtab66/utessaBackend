package com.crm.crm_backend.crm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.UUID;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.crm.application.FaxReceiver;
import com.crm.crm_backend.crm.application.RingCentralClient.RcApiException;
import com.crm.crm_backend.crm.application.RingCentralTokens;
import com.crm.crm_backend.tools.application.AiClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lowagie.text.Document;
import com.lowagie.text.Paragraph;
import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.PdfWriter;
import com.lowagie.text.pdf.parser.PdfTextExtractor;

import jakarta.servlet.http.Cookie;

/** The fax inbox over HTTP: receiving, uploading, splitting, matching, attaching. Only RingCentral and the AI are faked. */
@AutoConfigureMockMvc
@TestPropertySource(properties = { "ringcentral.enabled=true", "ringcentral.client-id=test-id", "ringcentral.client-secret=test-secret",
		"ringcentral.sync-interval-ms=3600000" })
class FaxInboxIntegrationTest extends BillingIntegrationTestBase {

	private static final String FAXES = "/api/v1/crm/phone/faxes";
	private static final String MEDIA = "https://media.ringcentral.com/restapi/v1.0/account/1/extension/2/message-store/";

	@MockitoBean
	RingCentralTokens tokens;
	@MockitoBean
	AiClient ai;

	@Autowired
	MockMvc mvc;
	@Autowired
	ObjectMapper json;
	@Autowired
	JdbcTemplate jdbc;
	@Autowired
	FaxReceiver receiver;
	@Autowired
	com.crm.crm_backend.crm.application.FaxAiRetry aiRetry;

	UUID org;
	Cookie owner;
	UUID connection;

	@BeforeEach
	void setUp() throws Exception {
		reset(tokens, ai);
		when(ai.status(any())).thenReturn(new AiClient.Status(true, true));
		// Only this test's line is read by this test's passes
		jdbc.update("UPDATE crm_rc_connections SET status = 'ERROR'");
		jdbc.update("UPDATE crm_faxes SET ai_status = NULL WHERE ai_status IS NOT NULL");
		org = practice(1).getId();
		owner = memberSession(org, "OWNER");
		connection = connect(org);
	}

	/* ── helpers ─────────────────────────────────────────────────────── */

	UUID connect(UUID practice) {
		UUID id = UUID.randomUUID();
		UUID user = jdbc.queryForObject("SELECT user_id FROM memberships WHERE organization_id = ? LIMIT 1", UUID.class, practice);
		jdbc.update("INSERT INTO crm_rc_connections (id, organization_id, user_id, access_token_enc) VALUES (?, ?, ?, 'x')", id, practice, user);
		return id;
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
		return json.readTree(r.getContentAsString());
	}

	String refused(int status, MockHttpServletRequestBuilder req, String body) throws Exception {
		MockHttpServletResponse r = call(owner, req, body);
		assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(status);
		return r.getContentAsString();
	}

	static UUID id(JsonNode n) {
		return UUID.fromString(n.path("id").asText());
	}

	/** A PDF whose pages say "page 1 {tag}", "page 2 {tag}"… */
	static byte[] pages(int n, String tag) throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		Document d = new Document();
		PdfWriter.getInstance(d, out);
		d.open();
		for (int i = 1; i <= n; i++) {
			d.newPage();
			d.add(new Paragraph("page " + i + " " + tag));
		}
		d.close();
		return out.toByteArray();
	}

	JsonNode upload(byte[] data, String name, String number) throws Exception {
		var req = multipart(FAXES + "/received").file(new MockMultipartFile("file", name, "application/octet-stream", data));
		return ok(number == null ? req : req.param("faxNumber", number), null);
	}

	JsonNode fax(UUID id) throws Exception {
		for (JsonNode f : ok(get(FAXES), null)) {
			if (id.toString().equals(f.path("id").asText())) {
				return f;
			}
		}
		return null;
	}

	static String record(String id, String from) {
		return """
				{"id":"%s","type":"Fax","direction":"Inbound","availability":"Alive","messageStatus":"Received","faxPageCount":2,
				 "creationTime":"%s","from":{"phoneNumber":"%s","name":"Heart Center"},
				 "attachments":[{"id":"9","type":"RenderedDocument","contentType":"application/pdf","uri":"%s%s/content/9"}]}
				""".formatted(id, java.time.Instant.now().minusSeconds(7200), from, MEDIA, id);
	}

	void ringCentralHas(String... records) throws Exception {
		when(tokens.call(eq(connection), eq("GET"), contains("messageType=Fax"), any()))
				.thenReturn(json.readTree("{\"records\":[" + String.join(",", records) + "],\"navigation\":{}}"));
	}

	UUID partner(String fax) throws Exception {
		return id(ok(post("/api/v1/crm/referral-partners"), "{\"name\":\"Heart Center\",\"fax\":\"" + fax + "\"}"));
	}

	/** An outgoing referral the office already has. */
	UUID sentReferral(String first, UUID partner) throws Exception {
		UUID patient = id(ok(post("/api/v1/crm/patients"), "{\"firstName\":\"%s\",\"lastName\":\"Lopez\",\"phone\":\"512555%04d\"}"
				.formatted(first, (int) (Math.random() * 10000))));
		UUID id = id(ok(post("/api/v1/crm/referrals"), """
				{"patientId":"%s","direction":"OUTBOUND","referralPartnerId":"%s","serviceRequested":"Cardiology consult","reason":"Chest pain"}
				""".formatted(patient, partner)));
		ok(post("/api/v1/crm/referrals/" + id + "/steps/sent-another-way"), "{\"how\":\"MAIL\"}");
		return id;
	}

	int count(String status) {
		return jdbc.queryForObject("SELECT COUNT(*) FROM crm_faxes WHERE organization_id = ? AND status = ?", Integer.class, org, status);
	}

	/* ── receiving ───────────────────────────────────────────────────── */

	@Test
	void faxesArriveOnceWithTheirPagesAndOffice() throws Exception {
		partner("(512) 555-0188");
		ringCentralHas(record("101", "+15125550188"), record("102", "+15125550177"));
		when(tokens.download(eq(connection), anyString(), anyInt())).thenReturn(pages(3, "x"));
		receiver.tick();
		receiver.tick();

		JsonNode all = ok(get(FAXES), null);
		assertThat(all).hasSize(2);
		JsonNode known = all.path(0).path("faxNumber").asText().endsWith("0188") ? all.path(0) : all.path(1);
		assertThat(known.path("partnerName").asText()).isEqualTo("Heart Center");
		assertThat(known.path("status").asText()).isEqualTo("RECEIVED");
		assertThat(known.path("pages").asInt()).isEqualTo(3);
		verify(tokens, times(2)).download(eq(connection), anyString(), anyInt());
		assertThat(ok(get(FAXES + "/waiting"), null).path("count").asInt()).isEqualTo(2);
		JsonNode state = ok(get(FAXES + "/receiving"), null);
		assertThat(state.path("connected").asBoolean()).isTrue();
		assertThat(state.path("error").isNull()).isTrue();
		assertThat(state.path("lastCheckedAt").isNull()).isFalse();
	}

	@Test
	void aShortOutageLosesNoFax() throws Exception {
		ringCentralHas(record("201", "+15125550188"));
		when(tokens.download(any(), anyString(), anyInt())).thenThrow(new RcApiException(503, "down", null, null)).thenReturn(pages(1, "x"));
		receiver.tick();
		assertThat(count("RECEIVED")).isZero();
		assertThat(ok(get(FAXES + "/receiving"), null).path("error").asText()).contains("did not answer");
		assertThat(jdbc.queryForObject("SELECT last_fax_sync_at IS NULL FROM crm_rc_connections WHERE id = ?", Boolean.class, connection)).isTrue();

		jdbc.update("UPDATE crm_rc_connections SET fax_checked_at = NOW() - INTERVAL '11 minutes' WHERE id = ?", connection);
		receiver.tick();
		assertThat(count("RECEIVED")).isEqualTo(1);
		assertThat(ok(get(FAXES + "/receiving"), null).path("error").isNull()).isTrue();
	}

	@Test
	void aFaxThatCannotBeReadIsStillListed() throws Exception {
		ringCentralHas(record("301", "+15125550188"), record("302", "+15125550188"));
		when(tokens.download(any(), contains("/301/"), anyInt())).thenThrow(new RcApiException(404, "gone", null, null));
		when(tokens.download(any(), contains("/302/"), anyInt())).thenReturn("<html>not a fax</html>".getBytes());
		receiver.tick();
		JsonNode all = ok(get(FAXES), null);
		assertThat(all).hasSize(2);
		for (JsonNode f : all) {
			assertThat(f.path("errorText").asText()).contains("Open it in RingCentral");
			refused(404, get(FAXES + "/" + f.path("id").asText() + "/document"), null);
		}
	}

	@Test
	void aMissingPermissionIsExplained() throws Exception {
		when(tokens.call(any(), anyString(), anyString(), any())).thenThrow(new RcApiException(403, "no", "InsufficientPermissions", null));
		receiver.tick();
		assertThat(ok(get(FAXES + "/receiving"), null).path("error").asText()).contains("Faxes permission");
		receiver.tick(); // waits 10 minutes before asking again
		verify(tokens, times(1)).call(any(), anyString(), anyString(), any());
	}

	/* ── uploading and splitting ─────────────────────────────────────── */

	@Test
	void uploadsAreCheckedByContentAndNotDoubled() throws Exception {
		byte[] scan = pages(2, UUID.randomUUID().toString());
		UUID id = id(upload(scan, "scan.pdf", null));
		JsonNode f = fax(id);
		assertThat(f.path("pages").asInt()).isEqualTo(2);
		assertThat(f.path("faxNumber").isNull()).isTrue();
		assertThat(refused(409, multipart(FAXES + "/received").file(new MockMultipartFile("file", "again.pdf", "application/pdf", scan)), null))
				.contains("already uploaded");
		refused(400, multipart(FAXES + "/received").file(new MockMultipartFile("file", "x.pdf", "application/pdf", "<script>".repeat(5).getBytes())), null);
		refused(400, multipart(FAXES + "/received").file(new MockMultipartFile("file", "y.pdf", "application/pdf", pages(1, "y"))).param("faxNumber", "123"), null);

		ByteArrayOutputStream tiff = new ByteArrayOutputStream();
		ImageIO.write(new BufferedImage(300, 400, BufferedImage.TYPE_BYTE_BINARY), "tiff", tiff);
		UUID t = id(upload(tiff.toByteArray(), "scan.tif", null));
		assertThat(call(owner, get(FAXES + "/" + t + "/document").param("view", "true"), null).getContentType()).isEqualTo("application/pdf");
		assertThat(call(owner, get(FAXES + "/" + t + "/document"), null).getContentType()).isEqualTo("image/tiff");
	}

	@Test
	void splitMakesOneFaxPerPatientAndCanBeUndone() throws Exception {
		UUID id = id(upload(pages(5, "z" + UUID.randomUUID()), "batch.pdf", "5125550188"));
		for (String bad : List.of("[1]", "[2,3]", "[1,6]", "[1,3,3]", "[1,null]")) {
			refused(400, post(FAXES + "/" + id + "/split"), "{\"starts\":" + bad + "}");
		}
		JsonNode parts = ok(post(FAXES + "/" + id + "/split"), "{\"starts\":[1,3]}");
		assertThat(parts).hasSize(2);
		assertThat(parts.path(1).path("pages").asInt()).isEqualTo(3);
		assertThat(parts.path(1).path("fileName").asText()).isEqualTo("batch pages 3-5.pdf");
		byte[] second = call(owner, get(FAXES + "/" + id(parts.path(1)) + "/document"), null).getContentAsByteArray();
		assertThat(new PdfTextExtractor(new PdfReader(second)).getTextFromPage(1)).contains("page 3");
		assertThat(fax(id).path("status").asText()).isEqualTo("SPLIT");
		refused(409, post(FAXES + "/" + id + "/split"), "{\"starts\":[1,2]}");

		ok(post(FAXES + "/" + id + "/reopen"), null);
		assertThat(fax(id).path("status").asText()).isEqualTo("RECEIVED");
		assertThat(fax(id(parts.path(0))).path("status").asText()).isEqualTo("NOT_NEEDED");
		refused(409, post(FAXES + "/" + id(parts.path(0)) + "/reopen"), null);
	}

	/* ── matching and attaching ──────────────────────────────────────── */

	@Test
	void aReportFindsItsReferralAndMovesItOn() throws Exception {
		UUID office = partner("512-555-0188");
		UUID referral = sentReferral("Maria", office);
		UUID other = sentReferral("Ahmed", partner("512-555-0199"));
		UUID id = id(upload(pages(2, "r" + UUID.randomUUID()), "report.pdf", "+1 (512) 555-0188"));

		JsonNode found = ok(get(FAXES + "/" + id + "/matches"), null);
		assertThat(found).hasSize(1);
		assertThat(found.path(0).path("referralId").asText()).isEqualTo(referral.toString());
		assertThat(ok(get(FAXES + "/" + id + "/matches").param("q", "ahmed lop"), null).path(0).path("referralId").asText()).isEqualTo(other.toString());
		assertThat(ok(get(FAXES + "/" + id + "/matches").param("q", other.toString().substring(0, 8).toUpperCase()), null).path(0).path("why").asText())
				.isEqualTo("Reference");

		JsonNode r = ok(post(FAXES + "/" + id + "/attach"), "{\"referralId\":\"" + referral + "\",\"as\":\"REPORT\"}");
		assertThat(r.path("status").asText()).isEqualTo("REPORT_RECEIVED");
		JsonNode f = fax(id);
		assertThat(f.path("status").asText()).isEqualTo("FILED");
		assertThat(f.path("patientName").asText()).isEqualTo("Maria Lopez");
		assertThat(f.path("referrals").path(0).path("id").asText()).isEqualTo(referral.toString());
		JsonNode detail = ok(get("/api/v1/crm/referrals/" + referral + "/detail"), null);
		assertThat(detail.path("documents").path(0).path("kind").asText()).isEqualTo("REPORT");
		assertThat(detail.path("faxes")).isEmpty(); // that list is what we sent
		refused(409, post(FAXES + "/" + id + "/attach"), "{\"referralId\":\"" + other + "\",\"as\":\"REPORT\"}");
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_access_log WHERE record_id = ? AND referral_id = ?", Integer.class, id, referral)).isEqualTo(1);
	}

	@Test
	void aReturnedFaxUpdatesTheStatus() throws Exception {
		UUID referral = sentReferral("Maria", partner("5125550188"));
		UUID id = id(upload(pages(1, "a" + UUID.randomUUID()), "reply.pdf", null));
		String body = "{\"referralId\":\"" + referral + "\",\"as\":\"ANSWER\",\"answer\":%s}";
		// A refused answer changes neither the referral nor the fax
		refused(400, post(FAXES + "/" + id + "/attach"), body.formatted("{\"status\":\"SCHEDULED\"}"));
		assertThat(fax(id).path("status").asText()).isEqualTo("RECEIVED");
		assertThat(ok(get("/api/v1/crm/referrals/" + referral + "/detail"), null).path("documents")).isEmpty();

		JsonNode r = ok(post(FAXES + "/" + id + "/attach"), body.formatted("{\"status\":\"SCHEDULED\",\"appointmentAt\":\"2027-01-20T15:00:00Z\"}"));
		assertThat(r.path("status").asText()).isEqualTo("SCHEDULED");
		assertThat(jdbc.queryForObject("SELECT source FROM crm_referral_events WHERE referral_id = ? AND to_status = 'SCHEDULED'", String.class, referral))
				.isEqualTo("RETURNED_FAX");
		// The reply is kept, but never faxed out again with the referral's own documents
		assertThat(jdbc.queryForObject("SELECT kind FROM crm_referral_documents WHERE referral_id = ?", String.class, referral)).isEqualTo("REPLY");
	}

	@Test
	void aFaxBecomesAnIncomingReferral() throws Exception {
		UUID id = id(upload(pages(1, "n" + UUID.randomUUID()), "new.pdf", "5125550188"));
		UUID referral = id(ok(post("/api/v1/crm/referrals"), """
				{"direction":"INBOUND","patientFirstName":"Omar","patientPhone":"5125551234","officeName":"City Clinic","sourceFaxId":"%s"}
				""".formatted(id)));
		JsonNode f = fax(id);
		assertThat(f.path("status").asText()).isEqualTo("FILED");
		assertThat(f.path("referrals").path(0).path("id").asText()).isEqualTo(referral.toString());
	}

	/* ── putting aside ───────────────────────────────────────────────── */

	@Test
	void wrongNumberTellsTheSenderWithoutPatientDetails() throws Exception {
		UUID id = id(upload(pages(2, "Patient Secret Name " + UUID.randomUUID()), "Secret Name.pdf", "5125550188"));
		refused(400, post(FAXES + "/" + id + "/not-needed"), "{\"reason\":\"NOPE\"}");
		ok(post(FAXES + "/" + id + "/not-needed"), "{\"reason\":\"WRONG_NUMBER\",\"tellSender\":true}");
		assertThat(fax(id).path("closedReason").asText()).isEqualTo("WRONG_NUMBER");
		byte[] sent = jdbc.queryForObject("SELECT file_data FROM crm_faxes WHERE organization_id = ? AND direction = 'OUT' AND status = 'QUEUED'", byte[].class, org);
		PdfReader letter = new PdfReader(sent);
		String text = new PdfTextExtractor(letter).getTextFromPage(1) + new PdfTextExtractor(letter).getTextFromPage(2);
		assertThat(text).contains("wrong number").contains("2 pages").doesNotContain("Secret");
		refused(409, post("/api/v1/crm/referrals"), """
				{"direction":"INBOUND","patientFirstName":"Omar","patientPhone":"5125551234","officeName":"City Clinic","sourceFaxId":"%s"}
				""".formatted(id));

		ok(post(FAXES + "/" + id + "/reopen"), null);
		assertThat(fax(id).path("status").asText()).isEqualTo("RECEIVED");
		UUID scan = id(upload(pages(1, "s" + UUID.randomUUID()), "s.pdf", null));
		refused(400, post(FAXES + "/" + scan + "/not-needed"), "{\"reason\":\"WRONG_NUMBER\",\"tellSender\":true}");
	}

	/* ── AI reading ──────────────────────────────────────────────────── */

	@Test
	void aiSuggestsButSavesNothing() throws Exception {
		UUID referral = sentReferral("Maria", partner("5125550188"));
		UUID id = id(upload(pages(3, "ai" + UUID.randomUUID()), "ai.pdf", null));
		when(ai.ask(eq(org), anyString(), anyString(), any(), anyLong())).thenReturn("""
				```json
				{"kind":"REPORT","summary":"A report.","reference":"%s","patientFirstName":"Maria","patientDateOfBirth":"2999-01-01",
				 "referringProviderNpi":"12","memberId":"null","urgent":false,"patientStarts":[1,3,9],"unclear":["Member ID"]}
				```""".formatted(referral.toString().substring(0, 8)));
		JsonNode read = ok(post(FAXES + "/" + id + "/read"), null);
		assertThat(read.path("referralId").asText()).isEqualTo(referral.toString());
		assertThat(read.path("patientFirstName").asText()).isEqualTo("Maria");
		// Values that can't be right are dropped, not shown
		assertThat(read.path("patientDateOfBirth").isNull()).isTrue();
		assertThat(read.path("referringProviderNpi").isNull()).isTrue();
		assertThat(read.path("memberId").isNull()).isTrue();
		assertThat(read.path("patientStarts").toString()).isEqualTo("[1,3]");
		assertThat(fax(id).path("status").asText()).isEqualTo("RECEIVED");
	}

	private void aiAnswers(String answer) {
		when(ai.ask(eq(org), anyString(), anyString(), any(), anyLong())).thenReturn(answer);
	}

	private void aiFails() {
		when(ai.ask(eq(org), anyString(), anyString(), any(), anyLong())).thenThrow(com.crm.crm_backend.shared.exception.ApiException.badRequest("down"));
	}

	private void retryIn(int minutes) {
		aiRetry.run(java.time.Instant.now().plusSeconds(minutes * 60L + 5));
	}

	/** A fax the AI could not read when somebody asked. */
	private UUID unread() throws Exception {
		UUID id = id(upload(pages(2, "retry" + UUID.randomUUID()), "r.pdf", null));
		aiFails();
		assertThat(refused(400, post(FAXES + "/" + id + "/read"), null)).contains("tries again by itself");
		assertThat(fax(id).path("aiStatus").asText()).isEqualTo("WAITING");
		return id;
	}

	private int asked() {
		int n = 0;
		for (org.mockito.invocation.Invocation i : mockingDetails(ai).getInvocations()) {
			n += "ask".equals(i.getMethod().getName()) ? 1 : 0;
		}
		return n;
	}

	@Test
	void aFaxTheAiCouldNotReadIsReadLater() throws Exception {
		UUID id = unread();
		aiRetry.run(java.time.Instant.now());
		assertThat(asked()).as("not before 10 minutes").isEqualTo(1);
		reset(ai);
		when(ai.status(any())).thenReturn(new AiClient.Status(true, true));
		aiAnswers("{\"kind\":\"REFERRAL\",\"summary\":\"A referral.\",\"patientFirstName\":\"Zelda\",\"patientDateOfBirth\":\"1980-02-03\",\"patientStarts\":[1]}");
		retryIn(10);
		assertThat(fax(id).path("aiStatus").asText()).isEqualTo("READ");
		assertThat(fax(id).path("status").asText()).as("nothing was decided").isEqualTo("RECEIVED");
		JsonNode read = ok(get(FAXES + "/" + id + "/reading"), null);
		assertThat(read.path("patientFirstName").asText()).isEqualTo("Zelda");
		assertThat(read.path("patientDateOfBirth").asText()).isEqualTo("1980-02-03");
		assertThat(call(memberSession(practice(1).getId(), "OWNER"), get(FAXES + "/" + id + "/reading"), null).getStatus()).isEqualTo(404);
		assertThat(call(memberSession(org, "BILLING"), get(FAXES + "/" + id + "/reading"), null).getStatus()).isEqualTo(403);
		retryIn(60);
		assertThat(asked()).isEqualTo(1);

		// Sorted: the reading goes away
		ok(post(FAXES + "/" + id + "/not-needed"), "{\"reason\":\"JUNK\"}");
		refused(404, get(FAXES + "/" + id + "/reading"), null);
		retryIn(60);
		assertThat(jdbc.queryForObject("SELECT ai_reading IS NULL AND ai_status IS NULL FROM crm_faxes WHERE id = ?", Boolean.class, id)).isTrue();
	}

	@Test
	void after3MoreTriesStaffAreAsked() throws Exception {
		UUID id = unread();
		retryIn(10);
		retryIn(20);
		assertThat(fax(id).path("aiStatus").asText()).isEqualTo("WAITING");
		retryIn(30);
		assertThat(fax(id).path("aiStatus").asText()).isEqualTo("FAILED");
		retryIn(60);
		assertThat(asked()).isEqualTo(4);

		// Asking again by hand starts over
		aiFails();
		refused(400, post(FAXES + "/" + id + "/read"), null);
		assertThat(fax(id).path("aiStatus").asText()).isEqualTo("WAITING");
	}

	@Test
	void theRetryWaitsWithoutAiAndSkipsFaxesWithoutPages() throws Exception {
		UUID id = unread();
		when(ai.status(any())).thenReturn(new AiClient.Status(true, false));
		retryIn(10);
		assertThat(jdbc.queryForObject("SELECT ai_tries FROM crm_faxes WHERE id = ?", Integer.class, id)).as("no try is lost").isZero();
		when(ai.status(any())).thenReturn(new AiClient.Status(true, true));
		jdbc.update("INSERT INTO ai_job_use (organization_id, month, used) VALUES (?, date_trunc('month', NOW() AT TIME ZONE 'America/New_York')::date, 300)", org);
		retryIn(20);
		assertThat(asked()).as("the month is used up").isEqualTo(1);
		jdbc.update("DELETE FROM ai_job_use WHERE organization_id = ?", org);
		// A virus was found: Utessa keeps no pages
		jdbc.update("UPDATE crm_faxes SET file_data = NULL WHERE id = ?", id);
		retryIn(30);
		assertThat(asked()).isEqualTo(1);
		refused(400, post(FAXES + "/" + id + "/read"), null);
		assertThat(asked()).isEqualTo(1);
	}

	@Test
	void withoutTheBaaNothingIsTriedAgain() throws Exception {
		UUID id = id(upload(pages(1, "nobaa" + UUID.randomUUID()), "n.pdf", null));
		when(ai.status(any())).thenReturn(new AiClient.Status(true, false));
		aiFails();
		refused(400, post(FAXES + "/" + id + "/read"), null);
		assertThat(fax(id).path("aiStatus").isNull()).isTrue();
	}

	/* ── who may do what ─────────────────────────────────────────────── */

	@Test
	void rolesAndOtherPracticesAreKeptOut() throws Exception {
		UUID id = id(upload(pages(2, "p" + UUID.randomUUID()), "p.pdf", null));
		Cookie stranger = memberSession(practice(1).getId(), "OWNER");
		assertThat(call(stranger, get(FAXES), null).getContentAsString()).isEqualTo("[]");
		Cookie billing = memberSession(org, "BILLING");
		for (Object[] who : new Object[][] { { stranger, 404 }, { billing, 403 } }) {
			Cookie c = (Cookie) who[0];
			int status = (int) who[1];
			assertThat(call(c, get(FAXES + "/" + id + "/document"), null).getStatus()).isEqualTo(status);
			assertThat(call(c, get(FAXES + "/" + id + "/matches"), null).getStatus()).isEqualTo(status);
			assertThat(call(c, post(FAXES + "/" + id + "/read"), null).getStatus()).isEqualTo(status);
			assertThat(call(c, post(FAXES + "/" + id + "/split"), "{\"starts\":[1,2]}").getStatus()).isEqualTo(status);
			assertThat(call(c, post(FAXES + "/" + id + "/not-needed"), "{\"reason\":\"JUNK\"}").getStatus()).isEqualTo(status);
			assertThat(call(c, post(FAXES + "/" + id + "/reopen"), null).getStatus()).isEqualTo(status);
			assertThat(call(c, post(FAXES + "/" + id + "/attach"), "{\"referralId\":\"" + UUID.randomUUID() + "\",\"as\":\"REPORT\"}").getStatus()).isEqualTo(status);
		}
		for (String url : List.of(FAXES, FAXES + "/waiting", FAXES + "/receiving")) {
			assertThat(call(billing, get(url), null).getStatus()).isEqualTo(403);
		}
		// A referral of another practice can't be reached through our fax
		refused(404, post(FAXES + "/" + id + "/attach"), "{\"referralId\":\"" + UUID.randomUUID() + "\",\"as\":\"REPORT\"}");
	}
}
