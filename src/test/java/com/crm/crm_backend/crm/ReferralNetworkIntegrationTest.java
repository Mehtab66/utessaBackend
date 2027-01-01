package com.crm.crm_backend.crm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.identity.application.TwoStepPolicy;
import com.crm.crm_backend.identity.domain.PlatformRole;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.marketing.api.dto.MktDtos.NpiResult;
import com.crm.crm_backend.marketing.application.NpiRegistryClient;
import com.crm.crm_backend.organization.domain.Organization;
import com.crm.crm_backend.shared.security.SessionCookieService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.servlet.http.Cookie;

/** Two practices in Utessa send each other referrals, over HTTP. Only the mail server and the NPI registry are faked. */
@AutoConfigureMockMvc
@TestPropertySource(properties = { "app.frontend-url=https://app.utessa.example", "app.mail.from=office@utessa.example",
		"app.file-encryption-key=test-file-key-0123456789abcdef0123456789", "ringcentral.sync-interval-ms=3600000", "referrals.free-monthly-sends=2" })
class ReferralNetworkIntegrationTest extends BillingIntegrationTestBase {

	private static final String R = "/api/v1/crm/referrals";
	private static final String NET = "/api/v1/crm/network";
	private static final String CHECKS = "/api/v1/platform/practice-checks";
	private static final String PUB = "/api/v1/public/referrals";

	@MockitoBean
	JavaMailSender mail;
	@MockitoBean
	NpiRegistryClient registry;
	@Autowired
	com.crm.crm_backend.crm.application.ReferralNetwork network;
	@Autowired
	MockMvc mvc;
	@Autowired
	ObjectMapper json;
	@Autowired
	JdbcTemplate jdbc;
	@Autowired
	TwoStepPolicy twoStep;

	/** One practice with its owner signed in. */
	record Office(UUID org, Cookie owner, String npi, String name) {
	}

	Office a;
	Office b;
	Cookie staff;

	@BeforeEach
	void setUp() throws Exception {
		reset(mail, registry);
		when(mail.createMimeMessage()).thenAnswer(i -> new MimeMessage((Session) null));
		when(registry.search(any())).thenAnswer(i -> {
			String npi = i.<NpiRegistryClient.Query>getArgument(0).npi();
			return List.of(new NpiResult(npi, "Registered " + npi, null, "Cardiology", null, "5125550100", "5125550101", "1 Main St", "Austin", "TX", "78701",
					"Organization", false));
		});
		jdbc.update("DELETE FROM crm_outside_limits");
		staff = superAdmin();
		a = office("Lakeside Clinic");
		b = office("Heart Center");
		join(a);
		join(b);
		approve(a);
		approve(b);
	}

	// ── joining and the check ───────────────────────────────────────────

	@Test
	void practiceJoinsOnlyAfterUtessaCalledTheRegisteredPhone() throws Exception {
		Office c = office("New Office");
		// Without two-step sign-in, terms or the right role there is no joining
		noTwoStep(c);
		refused(400, c.owner(), put(NET + "/me"), profile(c, true));
		withTwoStep(c);
		refused(400, c.owner(), put(NET + "/me"), profile(c, false));
		Cookie front = memberSession(c.org(), "FRONT");
		refused(403, front, put(NET + "/me"), profile(c, true));

		JsonNode mine = join(c);
		assertThat(mine.path("status").asText()).isEqualTo("PENDING");
		assertThat(mine.path("legalName").asText()).isEqualTo("Registered " + c.npi());
		String code = mine.path("code").asText();
		assertThat(code).matches("\\d{6}");
		// Everybody in the practice needs two-step from now on, and it can't be turned off
		assertThat(twoStep.required(c.org())).isTrue();
		refused(403, front, get(NET + "/me"), null);
		refused(400, c.owner(), put("/api/v1/team/security"), "{\"requireTwoStep\":false}");

		// Not checked: invisible and can't send
		assertThat(directory(a, "").toString()).doesNotContain(c.npi());
		UUID draft = draft(c, partner(c, b), "Ann", "Poe", "1980-01-01");
		refused(409, c.owner(), post(R + "/" + draft + "/steps/send-utessa"), "{}");

		// Only Utessa staff see the checks, and they never see the code
		refused(403, c.owner(), get(CHECKS), null);
		refused(403, c.owner(), post(CHECKS + "/" + c.org() + "/approve"), "{\"code\":\"" + code + "\"}");
		JsonNode checks = ok(staff, get(CHECKS), null);
		assertThat(checks.toString()).contains(c.npi()).doesNotContain(code).doesNotContain("code_enc");

		String wrong = "{\"code\":\"" + (code.equals("000000") ? "000001" : "000000") + "\"}";
		for (int i = 0; i < 5; i++) {
			refused(400, staff, post(CHECKS + "/" + c.org() + "/approve"), wrong);
		}
		refused(409, staff, post(CHECKS + "/" + c.org() + "/approve"), "{\"code\":\"" + code + "\"}");
		JsonNode again = ok(c.owner(), post(NET + "/me/new-code"), null);
		ok(staff, post(CHECKS + "/" + c.org() + "/approve"), "{\"code\":\"" + again.path("code").asText() + "\"}");
		assertThat(ok(c.owner(), get(NET + "/me"), null).path("status").asText()).isEqualTo("VERIFIED");
		assertThat(ok(c.owner(), get(NET + "/me"), null).path("code").isNull()).isTrue();
		assertThat(directory(a, c.npi())).hasSize(1);
		step(c, draft, "send-utessa", "{}");
		assertThat(jdbc.queryForList("SELECT action FROM network_practice_events WHERE organization_id = ?", String.class, c.org()))
				.contains("JOINED", "WRONG_CODE", "VERIFIED");
	}

	@Test
	void sameNpiCantBeUsedTwiceAndANewNpiNeedsANewCheck() throws Exception {
		Office c = new Office(practice(1).getId(), null, a.npi(), "Copy Cat");
		c = new Office(c.org(), memberSession(c.org(), "OWNER"), a.npi(), "Copy Cat");
		withTwoStep(c);
		refused(409, c.owner(), put(NET + "/me"), profile(c, true));

		// Changing only the profile keeps the check; another NPI starts a new one
		assertThat(ok(b.owner(), put(NET + "/me"), profile(b, false)).path("status").asText()).isEqualTo("VERIFIED");
		Office moved = new Office(b.org(), b.owner(), npi(), b.name());
		assertThat(ok(b.owner(), put(NET + "/me"), profile(moved, true)).path("status").asText()).isEqualTo("PENDING");
		UUID draft = draft(a, partner(a, b), "Ann", "Poe", "1980-01-01");
		refused(409, a.owner(), post(R + "/" + draft + "/steps/send-utessa"), "{}");
	}

	@Test
	void directoryIsAlphabeticalSearchableAndAddsAPartnerOnce() throws Exception {
		JsonNode found = directory(a, "heart center");
		JsonNode there = null;
		for (JsonNode n : found) {
			if (n.path("npi").asText().equals(b.npi())) {
				there = n;
			}
		}
		assertThat(there).isNotNull();
		assertThat(there.path("legalName").asText()).isEqualTo("Registered " + b.npi());
		assertThat(directory(a, a.npi())).isEmpty(); // never ourselves
		assertThat(ok(a.owner(), get(NET + "/practices").param("state", "ZZ"), null)).isEmpty();
		List<String> names = new ArrayList<>();
		directory(a, "").forEach(n -> names.add(n.path("name").asText().toLowerCase()));
		assertThat(names).isSorted();

		UUID one = UUID.fromString(ok(a.owner(), post(NET + "/practices/" + b.org() + "/partner"), null).path("id").asText());
		UUID two = UUID.fromString(ok(a.owner(), post(NET + "/practices/" + b.org() + "/partner"), null).path("id").asText());
		assertThat(one).isEqualTo(two);
		for (JsonNode p : ok(a.owner(), get("/api/v1/crm/referral-partners"), null)) {
			assertThat(p.path("onUtessa").asBoolean()).isEqualTo(p.path("id").asText().equals(one.toString()));
		}
		ok(b.owner(), put(NET + "/me"), profile(b, false).replace("\"listed\":true", "\"listed\":false"));
		assertThat(directory(a, b.npi())).isEmpty();
	}

	// ── one referral from start to end ──────────────────────────────────

	@Test
	void referralGoesFromSentToReportAndBothSeeTheSameStatus() throws Exception {
		UUID mine = draft(a, partner(a, b), "Maria", "Lopez", "1980-05-04");
		document(a, mine);
		JsonNode before = detail(a, mine);
		assertThat(before.path("network").path("canSend").asBoolean()).isTrue();
		assertThat(before.path("network").path("officeLegalName").asText()).isEqualTo("Registered " + b.npi());
		step(a, mine, "send-utessa", "{\"note\":\"Please see her this week\"}");
		assertThat(status(a, mine)).isEqualTo("DELIVERED");

		UUID theirs = other(mine);
		JsonNode got = detail(b, theirs);
		JsonNode r = got.path("referral");
		assertThat(r.path("direction").asText()).isEqualTo("INBOUND");
		assertThat(r.path("status").asText()).isEqualTo("RECEIVED");
		assertThat(r.path("patientName").asText()).isEqualTo("Maria Lopez");
		assertThat(r.path("reason").asText()).isEqualTo("Chest pain");
		assertThat(r.path("officeName").asText()).isEqualTo(a.name());
		assertThat(got.path("documents")).hasSize(1);
		assertThat(got.path("documents").get(0).path("fromOffice").asBoolean()).isTrue();
		assertThat(got.path("messages").get(0).path("body").asText()).isEqualTo("Please see her this week");
		// Internal things of the sender never arrive
		assertThat(got.toString()).doesNotContain("SECRET");
		assertThat(tasks(b)).contains("Referral: accept or decline Maria Lopez");

		// The sender sees who opened it
		assertThat(detail(a, mine).path("network").path("openedBy").asText()).isEqualTo("OWNER Tester");
		assertThat(history(a, mine)).contains("Referral opened by " + b.name());

		// Steps inside the receiving practice show as "accepted" only
		step(b, theirs, "accept", "{\"note\":\"INTERNAL step note\"}");
		assertThat(status(a, mine)).isEqualTo("ACCEPTED");
		String own = ok(b.owner(), put(R + "/private-steps"), "{\"steps\":[{\"name\":\"INTERNAL own step\"}]}").get(0).path("id").asText();
		ok(b.owner(), post(R + "/private-step"), "{\"ids\":[\"" + theirs + "\"],\"stepId\":\"" + own + "\"}");
		assertThat(detail(b, theirs).path("referral").path("nextStep").asText()).isEqualTo("INTERNAL own step");
		assertThat(status(a, mine)).isEqualTo("ACCEPTED");
		assertThat(detail(a, mine).toString()).doesNotContain("INTERNAL");
		step(b, theirs, "insurance", "{\"insuranceStatus\":\"ACTIVE\",\"authorizationStatus\":\"REQUESTED\"}");
		step(b, theirs, "insurance", "{\"insuranceStatus\":\"ACTIVE\",\"authorizationStatus\":\"APPROVED\"}");
		assertThat(status(a, mine)).isEqualTo("ACCEPTED");

		Instant when = Instant.now().plus(5, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);
		step(b, theirs, "schedule", "{\"appointmentAt\":\"" + when + "\",\"providerName\":\"Dr. Kim\"}");
		JsonNode mineNow = detail(a, mine);
		assertThat(mineNow.path("referral").path("status").asText()).isEqualTo("SCHEDULED");
		assertThat(Instant.parse(mineNow.path("referral").path("appointmentAt").asText())).isEqualTo(when);
		assertThat(mineNow.path("referral").path("appointmentProvider").asText()).isEqualTo("Dr. Kim");
		assertThat(mineNow.toString()).doesNotContain("INTERNAL");
		assertThat(mineNow.path("history").toString()).contains("From the other practice in Utessa").contains("OWNER Tester (" + b.name() + ")");

		// A moved appointment reaches the sender too, and so does a cancelled one
		String appt = jdbc.queryForObject("SELECT id::text FROM crm_appointments WHERE referral_id = ?", String.class, theirs);
		ok(b.owner(), patch("/api/v1/crm/appointments/" + appt + "/status"), "{\"status\":\"CANCELLED\",\"reason\":\"Doctor away\"}");
		assertThat(status(a, mine)).isEqualTo("ACCEPTED");
		step(b, theirs, "schedule", "{\"appointmentAt\":\"" + when.plus(1, ChronoUnit.DAYS) + "\"}");
		step(b, theirs, "seen", "{}");
		assertThat(status(a, mine)).isEqualTo("SEEN");

		step(a, mine, "ask-report", "{}");
		assertThat(tasks(b)).contains("Send the report for Maria Lopez to " + a.name());
		ok(b.owner(), multipart(R + "/" + theirs + "/send-report").file(OutsideOfficeIntegrationTest.pdf("file", "report.pdf")).param("how", "UTESSA"), null);
		assertThat(status(b, theirs)).isEqualTo("COMPLETED");
		JsonNode done = detail(a, mine);
		assertThat(done.path("referral").path("status").asText()).isEqualTo("REPORT_RECEIVED");
		JsonNode report = null;
		for (JsonNode d : done.path("documents")) {
			if (d.path("kind").asText().equals("REPORT")) {
				report = d;
			}
		}
		assertThat(report).isNotNull();
		MockHttpServletResponse file = call(a.owner(), get(R + "/" + mine + "/documents/" + report.path("id").asText() + "/file"), null);
		assertThat(new String(file.getContentAsByteArray(), 0, 4)).isEqualTo("%PDF");
		step(a, mine, "review", "{}");
		assertThat(status(a, mine)).isEqualTo("COMPLETED");

		// No email has the patient's name
		for (String m : mails()) {
			assertThat(m).doesNotContain("Maria").doesNotContain("Lopez").doesNotContain("Chest");
		}
	}

	@Test
	void questionsAnswersChangesAndMessagesGoBothWays() throws Exception {
		UUID mine = sent("Omar", "Reed", "1970-02-02");
		UUID theirs = other(mine);
		step(b, theirs, "ask-info", "{\"info\":\"Please send the last ECG\"}");
		JsonNode d = detail(a, mine);
		assertThat(d.path("referral").path("status").asText()).isEqualTo("NEEDS_INFO");
		assertThat(d.path("referral").path("needsInfo").asText()).isEqualTo("Please send the last ECG");
		assertThat(tasks(a)).anyMatch(t -> t.contains("needs information about Omar Reed"));

		document(a, mine);
		assertThat(detail(b, theirs).path("documents")).hasSize(1);
		step(a, mine, "send-utessa", "{\"note\":\"ECG added\"}");
		assertThat(status(a, mine)).isEqualTo("DELIVERED");
		assertThat(status(b, theirs)).isEqualTo("IN_REVIEW");

		// What was sent stays sent
		String doc = detail(a, mine).path("documents").get(0).path("id").asText();
		refused(409, a.owner(), delete(R + "/" + mine + "/documents/" + doc), null);
		String copy = detail(b, theirs).path("documents").get(0).path("id").asText();
		refused(400, b.owner(), delete(R + "/" + theirs + "/documents/" + copy), null);

		// A correction changes only that field at the other side, and the old value stays in the history
		jdbc.update("UPDATE crm_referrals SET authorization_number = 'THEIRS-1' WHERE id = ?", theirs);
		JsonNode r = detail(a, mine).path("referral");
		ok(a.owner(), put(R + "/" + mine), """
				{"patientId":"%s","direction":"OUTBOUND","referralPartnerId":"%s","serviceRequested":"Cardiology consult","reason":"Chest pain at night",
				 "notes":"SECRET two"}""".formatted(r.path("patientId").asText(), r.path("referralPartnerId").asText()));
		JsonNode changed = detail(b, theirs);
		assertThat(changed.path("referral").path("reason").asText()).isEqualTo("Chest pain at night");
		assertThat(changed.path("referral").path("authorizationNumber").asText()).isEqualTo("THEIRS-1");
		assertThat(changed.path("history").toString()).contains("Chest pain → Chest pain at night").doesNotContain("SECRET");
		// The patient and the office are fixed now
		UUID otherPatient = patient(a, "Zoe", "Hill", "1990-01-01");
		refused(400, a.owner(), put(R + "/" + mine), """
				{"patientId":"%s","direction":"OUTBOUND","referralPartnerId":"%s","serviceRequested":"X","reason":"Y"}"""
				.formatted(otherPatient, r.path("referralPartnerId").asText()));
		refused(409, a.owner(), post(R + "/" + mine + "/steps/send-link"), "{\"email\":\"x@y.example\",\"numberChecked\":true}");

		ok(b.owner(), post(R + "/" + theirs + "/messages"), "{\"text\":\"Can he come on Monday?\"}");
		JsonNode seen = detail(a, mine).path("messages");
		assertThat(seen.get(seen.size() - 1).path("fromOffice").asBoolean()).isTrue();
		assertThat(seen.get(seen.size() - 1).path("body").asText()).isEqualTo("Can he come on Monday?");
		ok(a.owner(), post(R + "/" + mine + "/messages/read"), null);
		JsonNode asSent = detail(b, theirs).path("messages");
		assertThat(asSent.get(asSent.size() - 1).path("readAt").isNull()).isFalse();

		// Declined with a reason; the sender picks another office
		step(b, theirs, "decline", "{\"reason\":\"Insurance not accepted\"}");
		JsonNode no = detail(a, mine).path("referral");
		assertThat(no.path("status").asText()).isEqualTo("DECLINED");
		assertThat(no.path("declineReason").asText()).isEqualTo("Insurance not accepted");
		assertThat(no.path("open").asBoolean()).isTrue();
	}

	@Test
	void cancellingTellsTheReceiverAndNothingIsDeleted() throws Exception {
		UUID mine = sent("Ida", "Cole", "1966-06-06");
		UUID theirs = other(mine);
		step(b, theirs, "accept", "{}");
		step(a, mine, "cancel", "{\"reason\":\"Patient moved away\"}");
		JsonNode r = detail(b, theirs).path("referral");
		assertThat(r.path("status").asText()).isEqualTo("CANCELLED");
		assertThat(r.path("closedReason").asText()).isEqualTo("Cancelled by " + a.name());
		assertThat(tasks(b)).anyMatch(t -> t.contains("cancelled the referral for Ida Cole"));
		// The patient behind a shared referral can't be deleted on either side
		refused(409, a.owner(), delete("/api/v1/crm/patients/" + detail(a, mine).path("referral").path("patientId").asText()), null);
		refused(409, b.owner(), delete("/api/v1/crm/patients/" + r.path("patientId").asText()), null);
		refused(409, a.owner(), post(R + "/" + mine + "/messages"), "{\"text\":\"Hello\"}");
	}

	// ── keeping practices apart ─────────────────────────────────────────

	@Test
	void onePracticeNeverOpensTheOthersRecords() throws Exception {
		UUID mine = draft(a, partner(a, b), "Nina", "Bell", "1991-09-09");
		document(a, mine);
		step(a, mine, "send-utessa", "{}");
		UUID theirs = other(mine);
		Office c = office("Third Practice");
		String docA = detail(a, mine).path("documents").get(0).path("id").asText();
		String docB = detail(b, theirs).path("documents").get(0).path("id").asText();
		assertThat(docA).isNotEqualTo(docB);
		record Try(Office who, UUID referral, String doc) {
		}
		for (Try t : List.of(new Try(b, mine, docA), new Try(a, theirs, docB), new Try(c, mine, docA), new Try(c, theirs, docB), new Try(b, theirs, docA))) {
			boolean ownReferral = t.referral().equals(theirs) && t.who() == b;
			Cookie who = t.who().owner();
			String base = R + "/" + t.referral();
			refused(404, who, get(base + "/documents/" + t.doc() + "/file"), null);
			if (ownReferral) {
				continue;
			}
			refused(404, who, get(base + "/detail"), null);
			refused(404, who, get(base), null);
			refused(404, who, get(base + "/preview"), null);
			refused(404, who, post(base + "/steps/accept"), "{}");
			refused(404, who, post(base + "/steps/cancel"), "{\"reason\":\"x\"}");
			refused(404, who, post(base + "/messages"), "{\"text\":\"x\"}");
			refused(404, who, post(base + "/same-patient"), "{}");
			refused(404, who, multipart(base + "/documents").file(OutsideOfficeIntegrationTest.pdf("file", "x.pdf")), null);
		}
		// The patients and lists stay apart too
		refused(404, b.owner(), get("/api/v1/crm/patients/" + detail(a, mine).path("referral").path("patientId").asText()), null);
		assertThat(ok(c.owner(), get(R), null)).isEmpty();
		assertThat(ok(a.owner(), get(R), null)).hasSize(1);
		assertThat(ok(b.owner(), get(R), null)).hasSize(1);
		// Each practice keeps its own access log
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_access_log WHERE organization_id = ? AND referral_id = ?", Integer.class, b.org(), mine)).isZero();
		assertThat(jdbc.queryForList("SELECT detail FROM crm_access_log WHERE organization_id = ? AND referral_id = ?", String.class, b.org(), theirs))
				.contains("Sent the referral in Utessa");
	}

	@Test
	void removedPracticeGetsNothingNew() throws Exception {
		UUID mine = sent("Gil", "Dunn", "1955-05-05");
		UUID waiting = draft(a, partner(a, b), "Tom", "Ray", "1944-04-04");
		refused(403, a.owner(), post(CHECKS + "/" + b.org() + "/reject"), "{\"reason\":\"x\"}");
		ok(staff, post(CHECKS + "/" + b.org() + "/reject"), "{\"reason\":\"Closed practice\"}");
		refused(409, a.owner(), post(R + "/" + waiting + "/steps/send-utessa"), "{}");
		refused(409, a.owner(), post(R + "/" + mine + "/messages"), "{\"text\":\"x\"}");
		refused(409, a.owner(), multipart(R + "/" + mine + "/documents").file(OutsideOfficeIntegrationTest.pdf("file", "x.pdf")), null);
		assertThat(detail(a, mine).path("documents")).isEmpty(); // nothing half saved
		assertThat(detail(b, other(mine)).path("documents")).isEmpty();
		assertThat(directory(a, b.npi())).isEmpty();
	}

	@Test
	void bothSidesCanWorkAtTheSameMoment() throws Exception {
		for (int i = 0; i < 6; i++) {
			UUID mine = sent(new String[] { "Pam", "Pia", "Poe", "Pip", "Peg", "Pat" }[i], "Same", "1980-01-0" + (i + 1));
			UUID theirs = other(mine);
			CompletableFuture<Integer> one = CompletableFuture.supplyAsync(() -> quiet(b.owner(), R + "/" + theirs + "/steps/accept", "{}"));
			CompletableFuture<Integer> two = CompletableFuture.supplyAsync(() -> quiet(a.owner(), R + "/" + mine + "/steps/cancel", "{\"reason\":\"Mistake\"}"));
			assertThat(one.get()).isIn(200, 409);
			assertThat(two.get()).isEqualTo(200);
			assertThat(status(a, mine)).isEqualTo("CANCELLED");
			assertThat(status(b, theirs)).isEqualTo("CANCELLED");
		}
	}

	// ── the same patient ────────────────────────────────────────────────

	@Test
	void knownPatientIsReusedOnlyWhenNameAndBirthDateMatch() throws Exception {
		UUID known = patient(b, "Rosa", "Diaz", "1975-03-03");
		UUID mine = sent("Rosa", "Diaz", "1975-03-03"); // another phone number: a person must look
		UUID theirs = other(mine);
		JsonNode d = detail(b, theirs);
		UUID extra = UUID.fromString(d.path("referral").path("patientId").asText());
		assertThat(extra).isNotEqualTo(known);
		assertThat(d.path("network").path("duplicates").get(0).path("id").asText()).isEqualTo(known.toString());
		assertThat(detail(a, mine).path("network").path("duplicates")).isEmpty(); // not the sender's business

		refused(400, b.owner(), post(R + "/" + theirs + "/same-patient"), "{\"patientId\":\"" + patient(b, "Some", "Body", "1999-01-01") + "\"}");
		JsonNode after = ok(b.owner(), post(R + "/" + theirs + "/same-patient"), "{\"patientId\":\"" + known + "\"}");
		assertThat(after.path("referral").path("patientId").asText()).isEqualTo(known.toString());
		assertThat(after.path("network").path("duplicates")).isEmpty();
		assertThat(jdbc.queryForObject("SELECT lead_status::text FROM crm_patients WHERE id = ?", String.class, extra)).isEqualTo("LOST");
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_tasks WHERE referral_id = ? AND patient_id <> ?", Integer.class, theirs, known)).isZero();

		// Same name, birth date and phone: the same record, no question
		jdbc.update("UPDATE crm_patients SET phone_normalized = (SELECT phone_normalized FROM crm_patients WHERE id = ?) WHERE id = ?",
				UUID.fromString(detail(a, mine).path("referral").path("patientId").asText()), known);
		UUID second = draftFor(a, partner(a, b), UUID.fromString(detail(a, mine).path("referral").path("patientId").asText()));
		step(a, second, "send-utessa", "{}");
		assertThat(detail(b, other(second)).path("referral").path("patientId").asText()).isEqualTo(known.toString());

		// Same name, other birth date: two people
		patient(b, "Leo", "Park", "1950-01-01");
		UUID third = sent("Leo", "Park", "2001-01-01");
		assertThat(detail(b, other(third)).path("network").path("duplicates")).isEmpty();
	}

	// ── free account ────────────────────────────────────────────────────

	@Test
	void officeMakesAFreeAccountAndItsReferralsMoveIn() throws Exception {
		String email = "owner-" + UUID.randomUUID() + "@skin.example";
		UUID partner = UUID.fromString(ok(a.owner(), post("/api/v1/crm/referral-partners"), "{\"name\":\"Skin Care\",\"specialty\":\"Dermatology\"}").path("id").asText());
		UUID mine = draft(a, partner, "Eva", "Stone", "1988-08-08");
		document(a, mine);
		step(a, mine, "send-link", "{\"email\":\"" + email + "\",\"numberChecked\":true,\"note\":\"Hello\"}");
		String token = OutsideOfficeIntegrationTest.find("referral#([\\w-]+)", lastMail());
		String session = open(token);
		JsonNode view = json.readTree(call(session, get(PUB + "/shared"), null).getContentAsString());
		assertThat(view.path("account").path("hasAccount").asBoolean()).isFalse();
		assertThat(view.path("account").path("received").asInt()).isEqualTo(1);

		// Before the account: who sent it and for what, never the patient, and nothing can be done with it
		assertThat(view.path("serviceRequested").asText()).isEqualTo("Cardiology consult");
		assertThat(view.path("canAnswer").asBoolean(true)).isFalse();
		assertThat(view.path("files")).isEmpty();
		assertThat(view.path("messages")).isEmpty();
		assertThat(view.toString()).doesNotContain("Eva").doesNotContain("Stone").doesNotContain("1988").doesNotContain("Chest").doesNotContain("Hello");
		refused(409, session, post(PUB + "/shared/answer"), "{\"status\":\"ACCEPTED\"}");
		refused(409, session, post(PUB + "/shared/messages"), "{\"text\":\"hi\"}");
		refused(409, session, get(PUB + "/shared/download"), null);
		refused(409, session, multipart(PUB + "/shared/files").file(OutsideOfficeIntegrationTest.pdf("file", "r.pdf")), null);
		UUID doc = jdbc.queryForObject("SELECT id FROM crm_referral_documents WHERE referral_id = ?", UUID.class, mine);
		refused(409, session, get(PUB + "/shared/files/" + doc), null);
		assertThat(status(a, mine)).isEqualTo("DELIVERED");
		assertThat(detail(a, mine).path("link").path("needsAccount").asBoolean()).isTrue();

		String body = "{\"practiceName\":\"Skin Care PLLC\",\"fullName\":\"Sam Lee\",\"password\":\"Long-enough-1\",\"phone\":\"2125550123\",\"teamSizeBand\":18,\"termsAccepted\":true}";
		refused(401, null, post(PUB + "/shared/account"), body);
		refused(400, session, post(PUB + "/shared/account"), body.replace("true", "false"));
		MockHttpServletResponse made = call(session, post(PUB + "/shared/account"), body);
		assertThat(made.getStatus()).as(made.getContentAsString()).isEqualTo(201);
		assertThat(made.getContentAsString()).isEmpty(); // the sign-in is only in the HttpOnly cookie
		assertThat(made.getHeader("Set-Cookie")).contains("HttpOnly");
		Cookie owner = made.getCookie(SessionCookieService.COOKIE_NAME);
		refused(409, session, post(PUB + "/shared/account"), body);

		// Right after it, the referral opens inside Utessa without another code and takes the answer. Nobody waits for the practice check.
		String linkId = view.path("account").path("linkId").asText();
		String inside = NET + "/waiting/" + linkId + "/open";
		assertThat(jdbc.queryForObject("SELECT o.team_size_band FROM organizations o JOIN memberships m ON m.organization_id = o.id "
				+ "JOIN users u ON u.id = m.user_id WHERE u.email = ? AND u.phone IS NOT NULL", Integer.class, email)).isEqualTo(18);
		refused(403, null, post(inside), null);
		refused(404, b.owner(), post(inside), null); // another practice
		refused(404, a.owner(), post(inside), null); // not even the sender
		UUID newOrg = UUID.fromString(ok(owner, get("/api/v1/auth/me"), null).path("organizationId").asText());
		refused(403, memberSession(newOrg, "ADMIN"), post(inside), null);
		jdbc.update("UPDATE users SET email_verified = FALSE WHERE email = ?", email);
		refused(404, owner, post(inside), null); // the email must be proven
		jdbc.update("UPDATE users SET email_verified = TRUE WHERE email = ?", email);
		JsonNode opened = ok(owner, post(inside), null);
		session = opened.path("session").asText();
		assertThat(opened.path("view").path("patientName").asText()).isEqualTo("Eva Stone");
		assertThat(opened.path("referralId").isNull()).isTrue();
		assertThat(detail(a, mine).path("link").path("lastOpenedBy").asText()).isEqualTo("Sam Lee");
		JsonNode full = json.readTree(call(session, get(PUB + "/shared"), null).getContentAsString());
		assertThat(full.path("patientName").asText()).isEqualTo("Eva Stone");
		assertThat(full.path("messages").get(0).path("body").asText()).isEqualTo("Hello");
		ok(session, post(PUB + "/shared/answer"), "{\"status\":\"ACCEPTED\"}");
		assertThat(status(a, mine)).isEqualTo("ACCEPTED");
		assertThat(detail(a, mine).path("link").path("needsAccount").asBoolean(true)).isFalse();
		assertThat(history(a, mine)).contains("The office made its Utessa account");

		// Only the referral pages, for free
		JsonNode me = ok(owner, get("/api/v1/auth/me"), null);
		assertThat(me.path("referralsOnly").asBoolean()).isTrue();
		assertThat(me.path("entitledModules").toString()).contains("crm");
		assertThat(me.path("permissions").toString()).contains("referrals").doesNotContain("appointments").doesNotContain("\"calls\"");
		// The paid pages are named, so the menu can show them with a crown
		assertThat(me.path("lockedPages").toString()).contains("\"appointments\"", "\"calls\"", "\"crmdash\"").doesNotContain("\"referrals\"", "\"patients\"");
		ok(owner, get(R), null);
		ok(owner, get("/api/v1/crm/tasks"), null);
		for (String paid : List.of("/api/v1/crm/appointments", "/api/v1/crm/phone/faxes", R + "/web-form", "/api/v1/crm/opportunities", "/api/v1/staff")) {
			refused(402, owner, get(paid), null);
		}
		Office c = new Office(UUID.fromString(me.path("organizationId").asText()), owner, npi(), "Skin Care PLLC");
		assertThat(ok(owner, get(R), null)).isEmpty(); // nothing before the check
		// ... but the owner sees that it waits, without patient details, and the link still asks for a code
		JsonNode waiting = ok(owner, get(NET + "/waiting"), null);
		assertThat(waiting).hasSize(1);
		assertThat(waiting.get(0).path("token").asText()).isEqualTo(token);
		assertThat(waiting.get(0).path("practiceName").asText()).isNotBlank();
		assertThat(waiting.toString()).doesNotContain("Eva").doesNotContain("Stone");
		assertThat(ok(memberSession(c.org(), "ADMIN"), get(NET + "/waiting"), null)).isEmpty();
		assertThat(ok(b.owner(), get(NET + "/waiting"), null)).isEmpty();
		withTwoStep(c);
		join(c);
		approve(c);

		// The referral is now in the new account, with its status, files and messages. An old address leads to it.
		JsonNode moved = ok(owner, post(inside), null);
		assertThat(moved.path("referralId").asText()).isEqualTo(other(mine).toString());
		assertThat(moved.path("session").isNull()).isTrue();
		assertThat(ok(owner, get(NET + "/waiting"), null)).isEmpty();
		UUID theirs = other(mine);
		JsonNode d = detail(c, theirs);
		assertThat(d.path("referral").path("status").asText()).isEqualTo("INSURANCE_VERIFICATION");
		assertThat(d.path("documents")).hasSize(1);
		assertThat(d.path("messages").get(0).path("fromOffice").asBoolean()).isTrue();
		assertThat(json.readTree(call(null, post(PUB + "/link"), "{\"token\":\"" + token + "\"}").getContentAsString()).path("state").asText()).isEqualTo("MOVED");
		refused(401, session, get(PUB + "/shared"), null);
		assertThat(detail(a, mine).path("link").path("state").asText()).isEqualTo("MOVED");
		step(c, theirs, "insurance", "{\"insuranceStatus\":\"ACTIVE\",\"authorizationStatus\":\"NOT_NEEDED\"}");
		Instant when = Instant.now().plus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);
		step(c, theirs, "schedule", "{\"appointmentAt\":\"" + when + "\"}");
		assertThat(status(a, mine)).isEqualTo("SCHEDULED");
		// No Appointments page here, so the date changes on the referral
		assertThat(detail(c, theirs).path("canMoveVisit").asBoolean()).isTrue();
		step(c, theirs, "schedule", "{\"appointmentAt\":\"" + when.plus(1, ChronoUnit.DAYS) + "\"}");
		assertThat(Instant.parse(detail(a, mine).path("referral").path("appointmentAt").asText())).isEqualTo(when.plus(1, ChronoUnit.DAYS));

		// The next referral to the same email goes straight in, without a link
		UUID next = draft(a, partner, "Ben", "Wood", "1979-07-07");
		JsonNode r = step(a, next, "send-link", "{\"email\":\"" + email + "\",\"numberChecked\":true}");
		assertThat(r.path("sentHow").asText()).isEqualTo("UTESSA");
		assertThat(detail(c, other(next)).path("referral").path("patientName").asText()).isEqualTo("Ben Wood");
	}

	@Test
	void joiningCountsForTheReceiverOnlyAndTheSenderNeedsNoCheck() throws Exception {
		UUID receiver = jwtService.parse(b.owner().getValue()).userId();
		String email = jdbc.queryForObject("SELECT email FROM users WHERE id = ?", String.class, receiver);
		jdbc.update("UPDATE users SET email_verified = FALSE WHERE id = ?", receiver);
		Office late = office("Late Clinic"); // never joins
		UUID partner = UUID.fromString(ok(late.owner(), post("/api/v1/crm/referral-partners"), "{\"name\":\"Heart\"}").path("id").asText());
		UUID old = draft(late, partner, "Ivy", "Moss", "1990-01-02");
		assertThat(step(late, old, "send-link", "{\"email\":\"" + email + "\",\"numberChecked\":true}").path("sentHow").asText()).isEqualTo("LINK");
		jdbc.update("UPDATE users SET email_verified = TRUE WHERE id = ?", receiver);

		// Left over from before: it moves in when the server starts, and twice changes nothing
		assertThat(ok(b.owner(), get(NET + "/waiting"), null)).hasSize(1);
		network.moveInLeftovers();
		network.moveInLeftovers();
		assertThat(ok(b.owner(), get(NET + "/waiting"), null)).isEmpty();
		assertThat(detail(b, other(old)).path("referral").path("patientName").asText()).isEqualTo("Ivy Moss");

		// A new one goes straight into the receiver's Incoming list
		UUID mine = draft(late, partner, "Max", "Hill", "1980-03-04");
		assertThat(step(late, mine, "send-link", "{\"email\":\"" + email + "\",\"numberChecked\":true}").path("sentHow").asText()).isEqualTo("UTESSA");
		UUID theirs = other(mine);
		JsonNode n = detail(b, theirs).path("network");
		assertThat(n.path("officeName").asText()).isEqualTo(jdbc.queryForObject("SELECT name FROM organizations WHERE id = ?", String.class, late.org()));
		assertThat(n.path("officeChecked").asBoolean(true)).isFalse();
		assertThat(n.path("canMessage").asBoolean()).isTrue();
		// Questions, answers and messages work both ways
		step(b, theirs, "ask-info", "{\"info\":\"ECG\"}");
		assertThat(status(late, mine)).isEqualTo("NEEDS_INFO");
		step(late, mine, "send-utessa", "{\"note\":\"Here it is\"}");
		assertThat(status(b, theirs)).isEqualTo("IN_REVIEW");
		ok(b.owner(), post(R + "/" + theirs + "/messages"), "{\"text\":\"Thanks\"}");
		step(b, theirs, "accept", "{}");
		assertThat(status(late, mine)).isEqualTo("ACCEPTED");

		// Choosing practices from the network is still for those who joined
		UUID known = UUID.fromString(ok(late.owner(), post("/api/v1/crm/referral-partners"), "{\"name\":\"Heart 2\",\"npi\":\"" + b.npi() + "\"}").path("id").asText());
		UUID direct = draft(late, known, "Amy", "West", "1970-05-06");
		assertThat(detail(late, direct).path("network").path("canSend").asBoolean(true)).isFalse();
		refused(409, late.owner(), post(R + "/" + direct + "/steps/send-utessa"), "{}");

		// A sender Utessa refused gets no way in
		join(late);
		ok(staff, post(CHECKS + "/" + late.org() + "/reject"), "{\"reason\":\"Not a practice\"}");
		assertThat(step(late, direct, "send-link", "{\"email\":\"" + email + "\",\"numberChecked\":true}").path("sentHow").asText()).isEqualTo("LINK");
		network.moveInLeftovers();
		assertThat(ok(b.owner(), get(NET + "/waiting"), null)).hasSize(1);
		refused(409, b.owner(), post(R + "/" + theirs + "/messages"), "{\"text\":\"x\"}");
	}


	@Test
	void freeAccountStartsOneTrialAndIsFreeAgainAfterIt() throws Exception {
		String trial = "/api/v1/billing/trial";
		String plan = "/api/v1/billing/entitlements";
		String paid = "/api/v1/crm/appointments";
		Organization o = practice(30);
		Cookie owner = memberSession(o.getId(), "OWNER");
		jdbc.update("UPDATE organizations SET referrals_free = TRUE WHERE id = ?", o.getId());
		evict(o.getId());
		// It had its trial at signup
		assertThat(ok(owner, get(plan), null).path("trialDaysAvailable").asInt(-1)).isZero();
		refused(409, owner, post(trial), null);

		// A free account starts without one
		jdbc.update("UPDATE organizations SET trial_ends_at = trial_starts_at WHERE id = ?", o.getId());
		evict(o.getId());
		assertThat(ok(owner, get(plan), null).path("trialDaysAvailable").asInt()).isEqualTo(14);
		refused(402, owner, get(paid), null);
		refused(403, memberSession(o.getId(), "FRONT"), post(trial), null);
		JsonNode on = ok(owner, post(trial), null);
		assertThat(on.path("state").asText()).isEqualTo("TRIAL");
		assertThat(on.path("trialDaysAvailable").asInt(-1)).isZero();
		Instant end = Instant.parse(on.path("trialEndsAt").asText());
		assertThat(end).isBetween(Instant.now().plus(13, ChronoUnit.DAYS), Instant.now().plus(15, ChronoUnit.DAYS));
		ok(owner, get(paid), null);
		JsonNode me = ok(owner, get("/api/v1/auth/me"), null);
		assertThat(me.path("referralsOnly").asBoolean(true)).isFalse();
		assertThat(me.path("lockedPages")).isEmpty();
		// Clicking again doesn't make it longer
		evict(o.getId());
		assertThat(Instant.parse(ok(owner, post(trial), null).path("trialEndsAt").asText())).isCloseTo(end, within(1, ChronoUnit.SECONDS));

		// Over: free again, and never a second trial
		jdbc.update("UPDATE organizations SET trial_starts_at = now() - interval '15 days', trial_ends_at = now() - interval '1 day' WHERE id = ?", o.getId());
		evict(o.getId());
		assertThat(ok(owner, get(plan), null).path("state").asText()).isEqualTo("FREE");
		ok(owner, get(R), null);
		refused(402, owner, get(paid), null);
		refused(409, owner, post(trial), null);
	}

	@Test
	void freeAccountSendsAFewReferralsAMonthAndReceivesWithoutALimit() throws Exception {
		Organization o = practice(30); // the trial is over
		Office c = new Office(o.getId(), memberSession(o.getId(), "OWNER"), npi(), "Free Office");
		refused(402, c.owner(), get(R), null);
		jdbc.update("UPDATE organizations SET referrals_free = TRUE WHERE id = ?", c.org());

		evict(c.org());
		withTwoStep(c);
		UUID toB = partner(c, b);
		UUID one = draft(c, toB, "One", "First", "1980-01-01");
		refused(409, c.owner(), post(R + "/" + one + "/steps/send-utessa"), "{}"); // not checked yet
		refused(409, c.owner(), post(R + "/" + one + "/steps/send-link"), "{\"email\":\"x@y.example\",\"numberChecked\":true}");
		join(c);
		approve(c);
		step(c, one, "send-utessa", "{}");
		step(c, draft(c, toB, "Two", "Second", "1980-01-02"), "send-utessa", "{}");
		UUID three = draft(c, toB, "Three", "Third", "1980-01-03");
		assertThat(detail(c, three).path("sendProblem").asText()).contains("2 referrals a month");
		refused(409, c.owner(), post(R + "/" + three + "/steps/send-utessa"), "{}");
		// Answering a question about an old one is not a new referral
		step(b, other(one), "ask-info", "{\"info\":\"ECG\"}");
		step(c, one, "send-utessa", "{}");
		UUID toC = partner(a, c);
		for (int i = 0; i < 4; i++) {
			step(a, draft(a, toC, new String[] { "Ira", "Ivy", "Ian", "Ida" }[i], "Coming", "1981-01-0" + (i + 1)), "send-utessa", "{}");
		}
		assertThat(ok(c.owner(), get(R).param("openOnly", "true"), null).size()).isEqualTo(3 + 4);
	}

	@Test
	void invitedPeopleOrTheNoticeAddressDontPullInReferralsOfOthers() throws Exception {
		String victim = "front-" + UUID.randomUUID() + "@victim.example";
		UUID partner = UUID.fromString(ok(a.owner(), post("/api/v1/crm/referral-partners"), "{\"name\":\"Victim Office\"}").path("id").asText());
		UUID mine = draft(a, partner, "Ivy", "Lane", "1961-01-01");
		step(a, mine, "send-link", "{\"email\":\"" + victim + "\",\"numberChecked\":true}");
		Office c = office("Curious Office");
		// The address is only typed as the notice email, or belongs to an invited member: no proof of who reads it
		ok(c.owner(), put(NET + "/me"), profile(c, true).replaceAll("\"notifyEmail\":\"[^\"]+\"", "\"notifyEmail\":\"" + victim + "\""));
		UUID member = jwtService.parse(memberSession(c.org(), "FRONT").getValue()).userId();
		jdbc.update("UPDATE users SET email = ? WHERE id = ?", victim, member);
		approve(c);
		assertThat(ok(c.owner(), get(R), null)).isEmpty();
		assertThat(detail(a, mine).path("link").path("state").asText()).isEqualTo("SENT");
		UUID next = draft(a, partner, "Ivy", "Lane", "1961-01-01");
		assertThat(step(a, next, "send-link", "{\"email\":\"" + victim + "\",\"numberChecked\":true}").path("sentHow").asText()).isEqualTo("LINK");
	}

	// ── helpers ─────────────────────────────────────────────────────────

	@Autowired
	com.crm.crm_backend.billing.application.EntitlementService entitlements;

	void evict(UUID org) {
		entitlements.evict(org);
	}

	static String npi() {
		return String.valueOf(1_000_000_000L + ThreadLocalRandom.current().nextLong(999_999_999L));
	}

	Office office(String name) {
		Organization o = practice(1);
		String full = name + " " + o.getSlug().substring(3, 9);
		Office x = new Office(o.getId(), memberSession(o.getId(), "OWNER"), npi(), full);
		withTwoStep(x);
		return x;
	}

	Cookie superAdmin() {
		User u = new User();
		u.setEmail("staff-" + UUID.randomUUID() + "@utessa.test");
		u.setPasswordHash("x");
		u.setFullName("Utessa Staff");
		u.setEmailVerified(true);
		u.setPlatformRole(PlatformRole.SUPERADMIN);
		u = userRepository.saveAndFlush(u);
		return new Cookie(SessionCookieService.COOKIE_NAME, jwtService.generateToken(u.getId(), null, u.getEmail(), "SUPERADMIN", true, true));
	}

	void withTwoStep(Office o) {
		setTwoStep(o, "x");
	}

	void noTwoStep(Office o) {
		setTwoStep(o, null);
	}

	private void setTwoStep(Office o, String secret) {
		UUID user = jwtService.parse(o.owner().getValue()).userId();
		jdbc.update("UPDATE users SET totp_secret_enc = ? WHERE id = ?", secret, user);
		twoStep.evictUser(user);
	}

	static String profile(Office o, boolean accept) {
		return """
				{"npi":"%s","displayName":"%s","specialty":"Cardiology","services":"Stress test","city":"Austin","state":"tx","phone":"5125550100",
				 "acceptingNew":true,"listed":true,"notifyEmail":"notices@%s.example","acceptTerms":%s}""".formatted(o.npi(), o.name(), o.npi(), accept);
	}

	JsonNode join(Office o) throws Exception {
		return ok(o.owner(), put(NET + "/me"), profile(o, true));
	}

	void approve(Office o) throws Exception {
		String code = ok(o.owner(), get(NET + "/me"), null).path("code").asText();
		ok(staff, post(CHECKS + "/" + o.org() + "/approve"), "{\"code\":\"" + code + "\"}");
	}

	JsonNode directory(Office o, String q) throws Exception {
		return ok(o.owner(), get(NET + "/practices").param("q", q), null);
	}

	/** A partner record with the other practice's NPI, typed by hand. */
	UUID partner(Office from, Office to) throws Exception {
		for (JsonNode p : ok(from.owner(), get("/api/v1/crm/referral-partners"), null)) {
			if (p.path("npi").asText().equals(to.npi())) {
				return UUID.fromString(p.path("id").asText());
			}
		}
		return UUID.fromString(ok(from.owner(), post("/api/v1/crm/referral-partners"), "{\"name\":\"%s\",\"npi\":\"%s\"}".formatted(to.name(), to.npi()))
				.path("id").asText());
	}

	UUID patient(Office o, String first, String last, String born) throws Exception {
		return UUID.fromString(ok(o.owner(), post("/api/v1/crm/patients"), "{\"firstName\":\"%s\",\"lastName\":\"%s\",\"dateOfBirth\":\"%s\",\"phone\":\"512%07d\"}"
				.formatted(first, last, born, ThreadLocalRandom.current().nextInt(10_000_000))).path("id").asText());
	}

	UUID draft(Office o, UUID partner, String first, String last, String born) throws Exception {
		return draftFor(o, partner, patient(o, first, last, born));
	}

	UUID draftFor(Office o, UUID partner, UUID patient) throws Exception {
		return UUID.fromString(ok(o.owner(), post(R), """
				{"patientId":"%s","direction":"OUTBOUND","referralPartnerId":"%s","serviceRequested":"Cardiology consult","reason":"Chest pain",
				 "notes":"SECRET internal note"}""".formatted(patient, partner)).path("id").asText());
	}

	UUID sent(String first, String last, String born) throws Exception {
		UUID id = draft(a, partner(a, b), first, last, born);
		step(a, id, "send-utessa", "{}");
		return id;
	}

	UUID other(UUID senderReferral) {
		return jdbc.queryForObject("SELECT receiver_referral_id FROM crm_referral_shares WHERE sender_referral_id = ?", UUID.class, senderReferral);
	}

	void document(Office o, UUID id) throws Exception {
		ok(o.owner(), multipart(R + "/" + id + "/documents").file(OutsideOfficeIntegrationTest.pdf("file", "note.pdf")).param("documentType", "Visit note"), null);
	}

	JsonNode step(Office o, UUID id, String step, String body) throws Exception {
		return ok(o.owner(), post(R + "/" + id + "/steps/" + step), body);
	}

	JsonNode detail(Office o, UUID id) throws Exception {
		return ok(o.owner(), get(R + "/" + id + "/detail"), null);
	}

	String status(Office o, UUID id) throws Exception {
		return ok(o.owner(), get(R + "/" + id), null).path("status").asText();
	}

	String history(Office o, UUID id) throws Exception {
		return detail(o, id).path("history").toString();
	}

	List<String> tasks(Office o) {
		return jdbc.queryForList("SELECT title FROM crm_tasks WHERE organization_id = ?", String.class, o.org());
	}

	String open(String token) throws Exception {
		ok(null, post(PUB + "/link/code"), "{\"token\":\"" + token + "\"}");
		String code = OutsideOfficeIntegrationTest.find("(?m)^(\\d{6})$", lastMail());
		return ok(null, post(PUB + "/link/open"), "{\"token\":\"%s\",\"code\":\"%s\",\"name\":\"Sam Lee\"}".formatted(token, code)).path("session").asText();
	}

	List<String> mails() throws Exception {
		ArgumentCaptor<MimeMessage> sent = ArgumentCaptor.forClass(MimeMessage.class);
		verify(mail, atLeast(0)).send(sent.capture());
		List<String> all = new ArrayList<>();
		for (MimeMessage m : sent.getAllValues()) {
			m.saveChanges();
			all.add(m.getSubject() + "\n" + text(m));
		}
		return all;
	}

	String lastMail() throws Exception {
		verify(mail, atLeastOnce()).send(any(MimeMessage.class));
		List<String> all = mails();
		return all.get(all.size() - 1);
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

	int quiet(Cookie who, String path, String body) {
		try {
			return call(who, post(path), body).getStatus();
		} catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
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
}
