package com.crm.crm_backend.crm;

import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.domain.PlatformRole;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.crm.application.FileEncryptionJob;
import com.crm.crm_backend.shared.security.FileCipher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lowagie.text.pdf.PdfAction;
import com.lowagie.text.pdf.PdfName;
import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.PdfWriter;

import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.servlet.http.Cookie;

/** Offices without Utessa, over HTTP: secure links, codes, answers, reports, the web form. Only the mail server is faked. */
@AutoConfigureMockMvc
@TestPropertySource(properties = { "app.frontend-url=https://app.utessa.example", "app.mail.from=office@utessa.example",
		"app.file-encryption-key=test-file-key-0123456789abcdef0123456789", "ringcentral.sync-interval-ms=3600000" })
class OutsideOfficeIntegrationTest extends BillingIntegrationTestBase {

	private static final String PUB = "/api/v1/public/referrals";
	private static final String OFFICE = "front@heart.example";
	private static final String LINK = "{\"email\":\"" + OFFICE + "\",\"numberChecked\":true}";

	@MockitoBean
	JavaMailSender mail;

	@Autowired
	MockMvc mvc;
	@Autowired
	ObjectMapper json;
	@Autowired
	JdbcTemplate jdbc;
	@Autowired
	FileEncryptionJob encryption;

	UUID org;
	Cookie owner;
	UUID partner;

	@BeforeEach
	void setUp() throws Exception {
		freshMail();
		jdbc.update("DELETE FROM crm_outside_limits");
		officeHasAccount();
		org = practice(1).getId();
		owner = memberSession(org, "OWNER");
		partner = UUID.fromString(ok(owner, post("/api/v1/crm/referral-partners"), "{\"name\":\"Heart Center\",\"specialty\":\"Cardiology\"}").path("id").asText());
	}

	/* ── helpers ─────────────────────────────────────────────────────── */

	/** The office that gets our referrals already uses Utessa. Offices without an account: ReferralNetworkIntegrationTest. */
	void officeHasAccount() {
		if (!userRepository.existsByEmailIgnoreCase(OFFICE)) {
			User u = new User();
			u.setEmail(OFFICE);
			u.setPasswordHash("x");
			u.setFullName("Anna Cole");
			u.setEmailVerified(true);
			u.setPlatformRole(PlatformRole.NONE);
			userRepository.saveAndFlush(u);
		}
	}

	void freshMail() {
		reset(mail);
		when(mail.createMimeMessage()).thenAnswer(i -> new MimeMessage((Session) null));
	}

	MockHttpServletResponse call(Object who, MockHttpServletRequestBuilder req, String body) throws Exception {
		if (who instanceof Cookie c) {
			req.cookie(c);
		} else if (who instanceof String session) {
			req.header("X-Referral-Session", session);
		}
		if (body != null) {
			req.contentType(MediaType.APPLICATION_JSON).content(body);
		}
		return mvc.perform(req).andReturn().getResponse();
	}

	JsonNode ok(Object who, MockHttpServletRequestBuilder req, String body) throws Exception {
		MockHttpServletResponse r = call(who, req, body);
		assertThat(r.getStatus()).as(r.getContentAsString()).isBetween(200, 299);
		return r.getContentAsString().isEmpty() ? null : json.readTree(r.getContentAsString());
	}

	void refused(int status, Object who, MockHttpServletRequestBuilder req, String body) throws Exception {
		MockHttpServletResponse r = call(who, req, body);
		assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(status);
	}

	static String url(UUID id, String rest) {
		return "/api/v1/crm/referrals/" + id + rest;
	}

	UUID outgoing() throws Exception {
		JsonNode p = ok(owner, post("/api/v1/crm/patients"), "{\"firstName\":\"Maria\",\"lastName\":\"Lopez\",\"phone\":\"512555%04d\"}"
				.formatted((int) (Math.random() * 10000)) );
		return UUID.fromString(ok(owner, post("/api/v1/crm/referrals"), """
				{"patientId":"%s","direction":"OUTBOUND","referralPartnerId":"%s","serviceRequested":"Cardiology consult","reason":"Chest pain",
				 "notes":"SECRET internal note"}""".formatted(p.path("id").asText(), partner)).path("id").asText());
	}

	UUID incoming() throws Exception {
		return UUID.fromString(ok(owner, post("/api/v1/crm/referrals"), """
				{"patientFirstName":"Omar","patientLastName":"Reed","patientPhone":"512556%04d","direction":"INBOUND","referralPartnerId":"%s",
				 "serviceRequested":"New patient visit"}""".formatted((int) (Math.random() * 10000), partner)).path("id").asText());
	}

	void document(UUID id, String type) throws Exception {
		ok(owner, multipart(url(id, "/documents")).file(pdf("file", "note.pdf")).param("documentType", type), null);
	}

	JsonNode step(UUID id, String step, String body) throws Exception {
		return ok(owner, post(url(id, "/steps/" + step)), body);
	}

	String status(UUID id) throws Exception {
		return ok(owner, get(url(id, "")), null).path("status").asText();
	}

	/** Everything in the newest email: address, subject and text. */
	String lastMail() throws Exception {
		ArgumentCaptor<MimeMessage> sent = ArgumentCaptor.forClass(MimeMessage.class);
		verify(mail, atLeastOnce()).send(sent.capture());
		List<MimeMessage> all = sent.getAllValues();
		MimeMessage m = all.get(all.size() - 1);
		m.saveChanges();
		return m.getAllRecipients()[0] + "\n" + m.getSubject() + "\n" + text(m);
	}

	private static String text(Part p) throws Exception {
		if (p.getContent() instanceof Multipart mp) {
			StringBuilder out = new StringBuilder();
			for (int i = 0; i < mp.getCount(); i++) {
				out.append(text(mp.getBodyPart(i))).append("\n");
			}
			return out.toString();
		}
		return String.valueOf(p.getContent());
	}

	static String find(String regex, String in) {
		Matcher m = Pattern.compile(regex).matcher(in);
		assertThat(m.find()).as(in).isTrue();
		return m.group(1);
	}

	String token() throws Exception {
		return find("https://app\\.utessa\\.example/referral#([\\w-]+)", lastMail());
	}

	String code(String token) throws Exception {
		jdbc.update("DELETE FROM crm_outside_limits");
		ok(null, post(PUB + "/link/code"), "{\"token\":\"" + token + "\"}");
		return find("(?m)^(\\d{6})$", lastMail());
	}

	MockHttpServletResponse tryOpen(String token, String code) throws Exception {
		return call(null, post(PUB + "/link/open"), "{\"token\":\"%s\",\"code\":\"%s\",\"name\":\"Anna Cole\"}".formatted(token, code));
	}

	String open(String token) throws Exception {
		MockHttpServletResponse r = tryOpen(token, code(token));
		assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
		return json.readTree(r.getContentAsString()).path("session").asText();
	}

	/** Sends the referral by link and opens it. */
	String shared(UUID id) throws Exception {
		step(id, "send-link", LINK);
		return open(token());
	}

	static byte[] pdfBytes(boolean script) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		com.lowagie.text.Document d = new com.lowagie.text.Document();
		PdfWriter w = PdfWriter.getInstance(d, out);
		d.open();
		d.add(new com.lowagie.text.Paragraph("Echo report text"));
		if (script) {
			w.addJavaScript("app.alert('x');");
			w.setOpenAction(PdfAction.javaScript("app.alert('x');", w));
		}
		d.close();
		return out.toByteArray();
	}

	static MockMultipartFile pdf(String field, String name) {
		return new MockMultipartFile(field, name, "application/pdf", pdfBytes(false));
	}

	/* ── outgoing ────────────────────────────────────────────────────── */

	@Test
	void officeOpensAnswersAndSendsTheReport() throws Exception {
		UUID id = outgoing();
		document(id, "Last visit note");
		refused(400, owner, post(url(id, "/steps/send-link")), "{\"email\":\"" + OFFICE + "\",\"numberChecked\":false}");
		refused(400, owner, post(url(id, "/steps/send-link")), "{\"numberChecked\":true}");
		step(id, "send-link", LINK);
		assertThat(status(id)).isEqualTo("SENT");

		// The email has no patient details
		assertThat(lastMail()).startsWith(OFFICE).doesNotContain("Maria").doesNotContain("Lopez").doesNotContain("Chest").doesNotContain("Cardiology");
		String token = token();

		// The link alone shows only the practice
		MockHttpServletResponse before = call(null, post(PUB + "/link"), "{\"token\":\"" + token + "\"}");
		assertThat(before.getContentAsString()).contains("READY").contains("@heart.example").doesNotContain("Lopez").doesNotContain(OFFICE);
		assertThat(before.getHeader("Cache-Control")).contains("no-store");
		refused(401, null, get(PUB + "/shared"), null);
		refused(401, token, get(PUB + "/shared"), null);

		String office = open(token);
		assertThat(status(id)).isEqualTo("DELIVERED");
		String seen = call(office, get(PUB + "/shared"), null).getContentAsString();
		assertThat(seen).contains("Maria Lopez").contains("Chest pain").contains("Last visit note").doesNotContain("SECRET");
		JsonNode view = json.readTree(seen);
		assertThat(view.path("canAnswer").asBoolean()).isTrue();
		String file = view.path("files").get(0).path("id").asText();
		assertThat(new PdfReader(call(office, get(PUB + "/shared/files/" + file), null).getContentAsByteArray()).getNumberOfPages()).isEqualTo(1);
		assertThat(new PdfReader(call(office, get(PUB + "/shared/download"), null).getContentAsByteArray()).getNumberOfPages()).isEqualTo(2);

		refused(400, office, post(PUB + "/shared/answer"), "{\"status\":\"COMPLETED\"}");
		refused(400, office, post(PUB + "/shared/answer"), "{\"status\":\"SCHEDULED\"}");
		ok(office, post(PUB + "/shared/answer"), "{\"status\":\"ACCEPTED\"}");
		ok(office, post(PUB + "/shared/answer"),
				"{\"status\":\"SCHEDULED\",\"appointmentAt\":\"2030-01-20T15:00:00Z\",\"providerName\":\"Dr. Shah\",\"timeZone\":\"America/Chicago\"}");
		JsonNode detail = ok(owner, get(url(id, "/detail")), null);
		assertThat(detail.path("referral").path("status").asText()).isEqualTo("SCHEDULED");
		assertThat(detail.path("referral").path("appointmentProvider").asText()).isEqualTo("Dr. Shah");
		assertThat(detail.path("history").toString()).contains("Anna Cole (Heart Center)").contains("Confirmed by the other office");
		assertThat(detail.path("link").path("state").asText()).isEqualTo("OPENED");

		// Messages both ways
		ok(office, post(PUB + "/shared/messages"), "{\"text\":\"Please bring old ECG\"}");
		assertThat(ok(owner, post(url(id, "/messages")), "{\"text\":\"Will do, Maria has it\"}").path("messages")).hasSize(2);
		assertThat(lastMail()).startsWith(OFFICE).doesNotContain("Maria").doesNotContain("ECG");

		// The report is rebuilt without scripts, then the referral waits for the review
		ok(office, multipart(PUB + "/shared/files").file(new MockMultipartFile("file", "C:\\x\\echo.pdf", "application/pdf", pdfBytes(true))), null);
		assertThat(status(id)).isEqualTo("REPORT_RECEIVED");
		JsonNode report = null;
		for (JsonNode d : ok(owner, get(url(id, "/detail")), null).path("documents")) {
			report = "REPORT".equals(d.path("kind").asText()) ? d : report;
		}
		assertThat(report.path("fileName").asText()).isEqualTo("echo.pdf");
		assertThat(report.path("fromOffice").asBoolean()).isTrue();
		PdfReader clean = new PdfReader(call(owner, get(url(id, "/documents/" + report.path("id").asText() + "/file")), null).getContentAsByteArray());
		assertThat(clean.getNumberOfPages()).isEqualTo(1);
		assertThat(clean.getJavaScript()).isNullOrEmpty();
		assertThat(clean.getCatalog().get(PdfName.OPENACTION)).isNull();
		assertThat(clean.getCatalog().get(PdfName.NAMES)).isNull();
		refused(409, office, post(PUB + "/shared/answer"), "{\"status\":\"DECLINED\",\"reason\":\"Other\"}");

		assertThat(ok(owner, get(url(id, "/access-log")), null).toString()).contains("Anna Cole (Heart Center)")
				.contains("Opened a document with the secure link");
	}

	@Test
	void wrongCodesLockTheLink() throws Exception {
		UUID id = outgoing();
		step(id, "send-link", LINK);
		String token = token();
		for (int round = 0; round < 2; round++) {
			String good = code(token);
			String bad = good.equals("000000") ? "000001" : "000000";
			for (int i = 0; i < 5; i++) {
				assertThat(tryOpen(token, bad).getStatus()).isEqualTo(400);
			}
			// Five wrong tries end the code, even for the right one; ten lock the link
			assertThat(tryOpen(token, good).getStatus()).isEqualTo(round == 0 ? 400 : 410);
		}
		refused(410, null, post(PUB + "/link/code"), "{\"token\":\"" + token + "\"}");
		assertThat(ok(owner, get(url(id, "/detail")), null).path("link").path("state").asText()).isEqualTo("LOCKED");

		step(id, "email-link", "{}");
		String fresh = token();
		assertThat(fresh).isNotEqualTo(token);
		open(fresh);
		assertThat(tryOpen(token, "123456").getStatus()).isEqualTo(410);
	}

	@Test
	void codesWorkOnceAndExpire() throws Exception {
		UUID id = outgoing();
		step(id, "send-link", LINK);
		String token = token();
		String code = code(token);
		assertThat(tryOpen(token, code).getStatus()).isEqualTo(200);
		assertThat(tryOpen(token, code).getStatus()).isEqualTo(400);
		code = code(token);
		jdbc.update("UPDATE crm_referral_link_codes SET expires_at = NOW() - INTERVAL '1 second'");
		assertThat(tryOpen(token, code).getStatus()).isEqualTo(400);
		// Asking again at once is refused
		refused(429, null, post(PUB + "/link/code"), "{\"token\":\"" + token + "\"}");
	}

	@Test
	void cancelledExpiredOrChangedLinksStopAtOnce() throws Exception {
		UUID one = outgoing();
		String first = shared(one);
		step(one, "cancel-link", "{}");
		refused(401, first, get(PUB + "/shared"), null);
		refused(409, owner, post(url(one, "/steps/email-link")), "{}");

		UUID two = outgoing();
		String second = shared(two);
		jdbc.update("UPDATE crm_referral_links SET expires_at = NOW() - INTERVAL '1 second' WHERE referral_id = ?", two);
		refused(401, second, get(PUB + "/shared"), null);

		UUID three = outgoing();
		String third = shared(three);
		step(three, "cancel", "{\"reason\":\"Duplicate referral\"}");
		refused(401, third, get(PUB + "/shared"), null);

		// Another patient on the same referral: the old link must not show them
		UUID four = outgoing();
		String fourth = shared(four);
		String other = ok(owner, post("/api/v1/crm/patients"), "{\"firstName\":\"Zed\",\"lastName\":\"Other\",\"phone\":\"5125559999\"}").path("id").asText();
		ok(owner, put(url(four, "")), """
				{"patientId":"%s","direction":"OUTBOUND","referralPartnerId":"%s","serviceRequested":"Consult","reason":"x","officeEmail":"%s"}"""
				.formatted(other, partner, OFFICE));
		refused(401, fourth, get(PUB + "/shared"), null);
	}

	@Test
	void sessionsEndAfterIdleTimeAndAfterEightHours() throws Exception {
		UUID id = outgoing();
		String office = shared(id);
		ok(office, get(PUB + "/shared"), null);
		jdbc.update("UPDATE crm_referral_link_sessions SET created_at = NOW() - INTERVAL '9 hours'");
		refused(401, office, get(PUB + "/shared"), null);
		step(id, "email-link", "{}");
		String again = open(token());
		jdbc.update("UPDATE crm_referral_link_sessions SET expires_at = NOW() - INTERVAL '1 second'");
		refused(401, again, get(PUB + "/shared"), null);
	}

	@Test
	void oneOfficeNeverReachesAnotherReferralOrPractice() throws Exception {
		UUID mine = outgoing();
		document(mine, "Mine");
		String office = shared(mine);

		UUID sibling = outgoing();
		document(sibling, "Other");
		refused(404, office, get(PUB + "/shared/files/" + documentOf(sibling)), null);

		// A second practice with its own referral, document and staff
		UUID firstOrg = org;
		Cookie firstOwner = owner;
		setUp();
		assertThat(org).isNotEqualTo(firstOrg);
		UUID foreign = outgoing();
		document(foreign, "Far");
		refused(404, office, get(PUB + "/shared/files/" + documentOf(foreign)), null);
		refused(404, owner, post(url(mine, "/steps/cancel-link")), "{}");
		refused(404, owner, post(url(mine, "/steps/email-link")), "{}");
		refused(404, owner, post(url(mine, "/messages")), "{\"text\":\"hi\"}");
		refused(404, owner, get(url(mine, "/detail")), null);
		// A referral that was never shared has no door at all
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_referral_links WHERE referral_id = ?", Integer.class, foreign)).isZero();
		ok(firstOwner, get(url(mine, "/detail")), null);
		// A staff sign-in is no key to the outside pages, and an outside session is no staff sign-in
		refused(401, owner, get(PUB + "/shared"), null);
		assertThat(call(office, get(url(mine, "/detail")), null).getStatus()).isIn(401, 403);
	}

	private UUID documentOf(UUID referral) {
		return jdbc.queryForObject("SELECT id FROM crm_referral_documents WHERE referral_id = ?", UUID.class, referral);
	}

	@Test
	void nothingIsSavedWhenTheEmailCannotGoOut() throws Exception {
		UUID id = outgoing();
		doThrow(new MailSendException("no")).when(mail).send(any(MimeMessage.class));
		refused(503, owner, post(url(id, "/steps/send-link")), LINK);
		assertThat(status(id)).isEqualTo("DRAFT");
		assertThat(ok(owner, get(url(id, "/detail")), null).path("link").isNull()).isTrue();
	}

	@Test
	void theFaxReferenceOnlyMailsTheSavedContact() throws Exception {
		UUID id = outgoing();
		step(id, "sent-another-way", "{\"how\":\"MAIL\"}");
		String ref = id.toString().substring(0, 8);
		jdbc.update("UPDATE crm_referral_partners SET email = ? WHERE id = ?", "Front@Heart.example", partner);
		freshMail();
		// The same answer for a wrong email and an unknown number, and no email goes out for them
		ok(null, post(PUB + "/reference"), "{\"reference\":\"" + ref + "\",\"email\":\"thief@bad.example\"}");
		ok(null, post(PUB + "/reference"), "{\"reference\":\"00000000\",\"email\":\"" + OFFICE + "\"}");
		ok(null, post(PUB + "/reference"), "{\"reference\":\"" + ref.toUpperCase() + "\",\"email\":\"" + OFFICE + "\"}");
		verify(mail, timeout(5000).times(1)).send(any(MimeMessage.class));
		assertThat(lastMail()).startsWith(OFFICE);
		String office = open(token());
		assertThat(status(id)).isEqualTo("DELIVERED");
		ok(office, post(PUB + "/shared/answer"), "{\"status\":\"DECLINED\",\"reason\":\"Not accepting new patients\"}");
		assertThat(status(id)).isEqualTo("DECLINED");
		for (int i = 0; i < 5; i++) {
			call(null, post(PUB + "/reference"), "{\"reference\":\"" + ref + "\",\"email\":\"x@y.example\"}");
		}
		refused(429, null, post(PUB + "/reference"), "{\"reference\":\"" + ref + "\",\"email\":\"" + OFFICE + "\"}");
	}

	/* ── incoming ────────────────────────────────────────────────────── */

	@Test
	void senderFollowsTheStatusAndOpeningTheReportClosesIt() throws Exception {
		UUID id = incoming();
		step(id, "ask-info", "{\"info\":\"Last lab results\",\"tellOffice\":true,\"how\":\"LINK\",\"email\":\"" + OFFICE + "\",\"numberChecked\":true}");
		assertThat(lastMail()).startsWith(OFFICE).doesNotContain("Reed").doesNotContain("lab");
		String sender = open(token());
		JsonNode view = ok(sender, get(PUB + "/shared"), null);
		assertThat(view.path("status").asText()).isEqualTo("NEEDS_INFO");
		assertThat(view.path("needsInfo").asText()).isEqualTo("Last lab results");
		assertThat(view.path("canAnswer").asBoolean()).isFalse();
		refused(404, sender, post(PUB + "/shared/answer"), "{\"status\":\"ACCEPTED\"}");
		refused(404, sender, get(PUB + "/shared/download"), null);
		ok(sender, multipart(PUB + "/shared/files").file(pdf("file", "labs.pdf")), null);
		assertThat(status(id)).isEqualTo("NEEDS_INFO");

		step(id, "accept", "{}");
		step(id, "insurance", "{\"insuranceStatus\":\"ACTIVE\",\"authorizationStatus\":\"NOT_NEEDED\"}");
		assertThat(ok(sender, get(PUB + "/shared"), null).path("status").asText()).isEqualTo("ACCEPTED");
		step(id, "schedule", "{\"appointmentAt\":\"2030-02-01T15:00:00Z\"}");
		step(id, "seen", "{}");

		// The referral stays open until the office opens the report
		ok(owner, multipart(url(id, "/send-report")).file(pdf("file", "visit.pdf")).param("how", "LINK").param("email", OFFICE)
				.param("numberChecked", "true"), null);
		assertThat(status(id)).isEqualTo("SEEN");
		JsonNode files = ok(sender, get(PUB + "/shared"), null).path("files");
		assertThat(files).hasSize(2);
		String report = null;
		for (JsonNode f : files) {
			report = f.path("yours").asBoolean() ? report : f.path("id").asText();
		}
		assertThat(call(sender, get(PUB + "/shared/files/" + report), null).getStatus()).isEqualTo(200);
		assertThat(status(id)).isEqualTo("COMPLETED");
		assertThat(ok(sender, get(PUB + "/shared"), null).path("open").asBoolean()).isFalse();
		refused(409, sender, post(PUB + "/shared/messages"), "{\"text\":\"late\"}");
	}

	/* ── web form ────────────────────────────────────────────────────── */

	private static final String WEB = """
			{"patientFirstName":"Lena","patientLastName":"Park","patientDateOfBirth":"1980-05-01","patientPhone":"(512) 555-0177","serviceRequested":"Sleep study",
			 "reason":"Snoring","urgent":true,"officeName":"River Clinic","referringProviderName":"Dr. Ito","officePhone":"512-555-0111","mayShare":true}""";

	MockHttpServletResponse send(String slug, String ticket, String form, MockMultipartFile... files) throws Exception {
		var req = multipart(PUB + "/forms/" + slug);
		req.file(new MockMultipartFile("form", "", "application/json", form.getBytes()));
		for (MockMultipartFile f : files) {
			req.file(f);
		}
		if (ticket != null) {
			req.header("X-Form-Ticket", ticket);
		}
		return mvc.perform(req).andReturn().getResponse();
	}

	String slug() throws Exception {
		return find("/refer/(.+)$", ok(owner, get("/api/v1/crm/referrals/web-form"), null).path("address").asText());
	}

	@Test
	void webFormReachesTheInboxAndTheSenderFollowsIt() throws Exception {
		String slug = slug();
		refused(404, null, get(PUB + "/forms/" + slug), null);
		ok(owner, put("/api/v1/crm/referrals/web-form"), "{\"enabled\":true,\"intro\":\"We see adults.\"}");
		assertThat(ok(null, get(PUB + "/forms/" + slug), null).path("intro").asText()).isEqualTo("We see adults.");

		assertThat(send(slug, null, WEB).getStatus()).isEqualTo(401);
		String sender = "\"email\":\"desk@river.example\"";
		ok(null, post(PUB + "/forms/" + slug + "/code"), "{" + sender + "}");
		String code = find("(?m)^(\\d{6})$", lastMail());
		refused(400, null, post(PUB + "/forms/" + slug + "/check"), "{" + sender + ",\"code\":\"" + (code.equals("000000") ? "1" : "000000") + "\"}");
		String ticket = ok(null, post(PUB + "/forms/" + slug + "/check"), "{" + sender + ",\"code\":\"" + code + "\"}").path("ticket").asText();

		assertThat(send(slug, ticket, WEB.replace("\"mayShare\":true", "\"mayShare\":false")).getStatus()).isEqualTo(400);
		assertThat(send(slug, ticket, WEB, new MockMultipartFile("files", "x.pdf", "application/pdf", "MZ not a pdf".getBytes())).getStatus()).isEqualTo(400);
		MockHttpServletResponse sent = send(slug, ticket, WEB, pdf("files", "labs.pdf"));
		assertThat(sent.getStatus()).as(sent.getContentAsString()).isEqualTo(200);
		assertThat(lastMail()).startsWith("desk@river.example").doesNotContain("Lena").doesNotContain("Park").doesNotContain("Snoring");
		String office = open(token());
		assertThat(ok(office, get(PUB + "/shared"), null).path("status").asText()).isEqualTo("NEW");
		refused(409, office, post(PUB + "/shared/messages"), "{\"text\":\"hi\"}");

		// Staff: it waits in the Faxes inbox and nothing is created yet
		JsonNode fax = ok(owner, get("/api/v1/crm/phone/faxes"), null).get(0);
		assertThat(fax.path("source").asText()).isEqualTo("WEB_FORM");
		assertThat(fax.path("status").asText()).isEqualTo("RECEIVED");
		assertThat(fax.path("pages").asInt()).isEqualTo(2);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_referrals WHERE organization_id = ?", Integer.class, org)).isZero();
		String faxId = fax.path("id").asText();
		JsonNode form = ok(owner, get("/api/v1/crm/phone/faxes/" + faxId + "/form"), null);
		assertThat(form.path("form").path("patientLastName").asText()).isEqualTo("Park");
		assertThat(form.path("officeEmail").asText()).isEqualTo("desk@river.example");

		String id = ok(owner, post("/api/v1/crm/referrals"), """
				{"patientFirstName":"Lena","patientLastName":"Park","patientPhone":"5125550177","direction":"INBOUND","officeName":"River Clinic",
				 "officeEmail":"desk@river.example","serviceRequested":"Sleep study","sourceFaxId":"%s"}""".formatted(faxId)).path("id").asText();
		step(UUID.fromString(id), "accept", "{}");
		assertThat(ok(office, get(PUB + "/shared"), null).path("status").asText()).isEqualTo("ACCEPTED");

		// Another practice can't read the form, and the ticket does not work there
		setUp();
		refused(404, owner, get("/api/v1/crm/phone/faxes/" + faxId + "/form"), null);
		ok(owner, put("/api/v1/crm/referrals/web-form"), "{\"enabled\":true}");
		assertThat(send(slug(), ticket, WEB).getStatus()).isEqualTo(401);
	}

	/* ── files ───────────────────────────────────────────────────────── */

	@Test
	void filesAreEncryptedAndOldOnesAreCaughtUp() throws Exception {
		UUID id = outgoing();
		document(id, "Last visit note");
		UUID doc = documentOf(id);
		assertThat(FileCipher.isEncrypted(stored(id))).isTrue();
		// As if saved before the key existed
		jdbc.update("UPDATE crm_referral_documents SET file_data = ? WHERE referral_id = ?", pdfBytes(false), id);
		assertThat(call(owner, get(url(id, "/documents/" + doc + "/file")), null).getContentAsByteArray()).startsWith("%PDF".getBytes());
		while (encryption.run() > 0) {
			// a few at a time
		}
		assertThat(FileCipher.isEncrypted(stored(id))).isTrue();
		assertThat(call(owner, get(url(id, "/documents/" + doc + "/file")), null).getContentAsByteArray()).startsWith("%PDF".getBytes());
	}

	@Test
	void operationsFilesAreEncryptedAndOldOnesAreCaughtUp() throws Exception {
		String file = json.readTree(mvc.perform(multipart("/api/v1/operations/files")
				.file(new MockMultipartFile("file", "a.pdf", "application/pdf", pdfBytes(false))).cookie(owner)
				.param("space", "TRAINING")).andReturn().getResponse().getContentAsString()).path("id").asText();
		UUID id = UUID.fromString(file);
		assertThat(FileCipher.isEncrypted(vault(id))).isTrue();
		// As if saved before the key existed
		jdbc.update("UPDATE ops_file_blobs SET data = ? WHERE file_id = ?", pdfBytes(false), id);
		while (encryption.run() > 0) {
			// a few at a time
		}
		assertThat(FileCipher.isEncrypted(vault(id))).isTrue();
		assertThat(call(owner, get("/api/v1/operations/files/" + id + "/content"), null).getContentAsByteArray()).startsWith("%PDF".getBytes());
	}

	private byte[] vault(UUID file) {
		return jdbc.queryForObject("SELECT data FROM ops_file_blobs WHERE file_id = ?", byte[].class, file);
	}

	private byte[] stored(UUID referral) {
		return jdbc.queryForObject("SELECT file_data FROM crm_referral_documents WHERE referral_id = ?", byte[].class, referral);
	}
}
