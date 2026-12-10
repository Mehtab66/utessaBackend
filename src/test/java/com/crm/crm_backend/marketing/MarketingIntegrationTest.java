package com.crm.crm_backend.marketing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.crm.domain.Appointment;
import com.crm.crm_backend.crm.domain.AppointmentStatus;
import com.crm.crm_backend.crm.domain.Lifecycle;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.domain.PhoneMessage;
import com.crm.crm_backend.crm.infrastructure.AppointmentRepository;
import com.crm.crm_backend.crm.infrastructure.MessageRepository;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.crm.infrastructure.ReferralPartnerRepository;
import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.marketing.api.dto.MktDtos.NpiResult;
import com.crm.crm_backend.marketing.application.Dispatcher;
import com.crm.crm_backend.marketing.application.KeywordService;
import com.crm.crm_backend.marketing.application.MailGateway;
import com.crm.crm_backend.marketing.application.NpiRegistryClient;
import com.crm.crm_backend.marketing.application.SmsGateway;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

/** Marketing end to end over HTTP: consent, opt-outs, campaigns, quiet hours, reviews, outreach, automations, social. */
@AutoConfigureMockMvc
class MarketingIntegrationTest extends BillingIntegrationTestBase {

	@MockitoBean
	SmsGateway sms;
	@MockitoBean
	MailGateway mail;
	@MockitoBean
	NpiRegistryClient npi;

	@Autowired
	MockMvc mvc;
	@Autowired
	ObjectMapper json;
	@Autowired
	PatientRepository patients;
	@Autowired
	AppointmentRepository appointments;
	@Autowired
	MessageRepository messages;
	@Autowired
	ReferralPartnerRepository partners;
	@Autowired
	KeywordService keywords;
	@Autowired
	Dispatcher dispatcher;
	@Autowired
	JdbcTemplate jdbc;

	UUID org;
	Cookie owner;
	Cookie front;
	Cookie member;
	String tag;

	@BeforeEach
	void setUp() throws Exception {
		org = practice(1).getId();
		owner = memberSession(org, "OWNER");
		front = memberSession(org, "FRONT");
		member = memberSession(org, "MEMBER");
		tag = "t" + UUID.randomUUID().toString().substring(0, 8);
		reset(sms, mail, npi);
		when(sms.send(any(), any(), any(), any(), any(), any())).thenReturn(new SmsGateway.Result("SENT", null, null));
		when(mail.send(any(), any(), any(), any(), any(), any(), any())).thenReturn(new MailGateway.Result("SENT", null));
		settings(zoneAtHour(12), true);
	}

	/* ── helpers ─────────────────────────────────────────────────────── */

	/** A fixed-offset zone where it is about {@code hour} o'clock right now, so quiet hours are predictable. */
	static String zoneAtHour(int hour) {
		int utc = Instant.now().atZone(ZoneOffset.UTC).getHour();
		int diff = hour - utc;
		if (diff > 12) {
			diff -= 24;
		}
		if (diff < -12) {
			diff += 24;
		}
		// Etc/GMT signs are reversed: Etc/GMT-3 is UTC+3.
		String id = diff == 0 ? "Etc/UTC" : "Etc/GMT" + (diff > 0 ? "-" : "+") + Math.abs(diff);
		ZoneId.of(id);
		return id;
	}

	void settings(String zone, boolean withAddress) throws Exception {
		String address = withAddress ? "\"street\":\"1 Main St\",\"city\":\"Austin\",\"state\":\"TX\",\"zip\":\"78701\"," : "\"street\":null,";
		send(owner, put("/api/v1/marketing/settings"), """
				{"senderName":"Sunrise Clinic",%s"timezone":"%s","quietStartHour":8,"quietEndHour":21,"reviewUrl":null}
				""".formatted(address, zone)).andExpect(status().isOk());
	}

	ResultActions send(Cookie who, MockHttpServletRequestBuilder req, String body) throws Exception {
		if (who != null) {
			req.cookie(who);
		}
		if (body != null) {
			req.contentType(MediaType.APPLICATION_JSON).content(body);
		}
		return mvc.perform(req);
	}

	JsonNode body(ResultActions r) throws Exception {
		return json.readTree(r.andReturn().getResponse().getContentAsString());
	}

	Patient patient(String name, String phone, String email, Lifecycle stage) {
		Patient p = new Patient();
		p.setOrganizationId(org);
		p.setFullName(name);
		p.setFirstName(name.split(" ")[0]);
		p.setPhone(phone);
		p.setPhoneNormalized(phone == null ? null : phone.replaceAll("[^0-9]", ""));
		p.setEmail(email);
		p.setLifecycleStage(stage);
		p.setTags(tag);
		return patients.saveAndFlush(p);
	}

	void grantMarketing(UUID patientId, String channel) throws Exception {
		send(owner, post("/api/v1/marketing/consent/patients/" + patientId), """
				{"channel":"%s","purpose":"MARKETING","status":"GRANTED","source":"PAPER_FORM",
				 "wording":"I agree to receive marketing messages.","evidence":"Signed intake form"}
				""".formatted(channel)).andExpect(status().isOk());
	}

	UUID audience() throws Exception {
		return UUID.fromString(body(send(owner, post("/api/v1/marketing/audiences"), """
				{"name":"Tagged %s","filters":{"tag":"%s"}}
				""".formatted(tag, tag)).andExpect(status().isCreated())).get("id").asText());
	}

	UUID campaign(UUID audience, String channel, String purpose, String subject, String text) throws Exception {
		java.util.Map<String, Object> m = new java.util.HashMap<>();
		m.put("name", "Spring check-ups");
		m.put("channel", channel);
		m.put("purpose", purpose);
		m.put("audienceId", audience.toString());
		m.put("subject", subject);
		m.put("body", text);
		return UUID.fromString(body(send(owner, post("/api/v1/marketing/campaigns"), json.writeValueAsString(m))
				.andExpect(status().isCreated())).get("id").asText());
	}

	/* ── tests ───────────────────────────────────────────────────────── */

	@Test
	void settingsNeedAdminAndKeepTextsInsideFederalHours() throws Exception {
		send(owner, get("/api/v1/marketing/settings"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.practiceName").value("Sunrise Clinic"))
				.andExpect(jsonPath("$.canEdit").value(true))
				.andExpect(jsonPath("$.missing.length()").value(1));
		send(owner, put("/api/v1/marketing/settings"), "{\"quietStartHour\":7,\"quietEndHour\":21}").andExpect(status().isBadRequest());
		send(owner, put("/api/v1/marketing/settings"), "{\"reviewUrl\":\"http://insecure\"}").andExpect(status().isBadRequest());
		send(front, get("/api/v1/marketing/settings"), null).andExpect(status().isOk()).andExpect(jsonPath("$.canEdit").value(false));
		send(front, put("/api/v1/marketing/settings"), "{}").andExpect(status().isForbidden());
		send(member, get("/api/v1/marketing/overview"), null).andExpect(status().isForbidden());
		send(owner, get("/api/v1/marketing/overview"), null).andExpect(status().isOk());
	}

	@Test
	void marketingConsentMustBeWrittenAndHistoryCannotBeChanged() throws Exception {
		Patient p = patient("Ana Lopez", "512-555-0101", "ana@example.test", Lifecycle.PATIENT);
		send(owner, post("/api/v1/marketing/consent/patients/" + p.getId()), """
				{"channel":"SMS","purpose":"MARKETING","status":"GRANTED","source":"STAFF","wording":"ok","evidence":"phone"}
				""").andExpect(status().isBadRequest());
		send(owner, post("/api/v1/marketing/consent/patients/" + p.getId()), """
				{"channel":"SMS","purpose":"MARKETING","status":"GRANTED","source":"PAPER_FORM"}
				""").andExpect(status().isBadRequest());
		grantMarketing(p.getId(), "SMS");
		send(owner, post("/api/v1/marketing/consent/patients/" + p.getId()), """
				{"channel":"SMS","purpose":"CARE","status":"GRANTED","source":"STAFF"}
				""").andExpect(status().isOk())
				.andExpect(jsonPath("$.current.smsMarketing").value("YES"))
				.andExpect(jsonPath("$.current.smsCare").value("YES"))
				.andExpect(jsonPath("$.history.length()").value(2))
				.andExpect(jsonPath("$.smsMarketingBlock").doesNotExist());
		assertThat(patients.findById(p.getId()).orElseThrow().isConsentSms()).isTrue();

		send(owner, post("/api/v1/marketing/consent/patients/" + p.getId()), """
				{"channel":"SMS","purpose":"MARKETING","status":"REVOKED","source":"STAFF","evidence":"Asked at front desk"}
				""").andExpect(status().isOk())
				.andExpect(jsonPath("$.current.smsMarketing").value("REVOKED"))
				.andExpect(jsonPath("$.smsMarketingBlock").value("Withdrew marketing consent"))
				.andExpect(jsonPath("$.current.smsCare").value("YES"));

		// The consent ledger and audit trail are append-only in the database.
		assertThatThrownBy(() -> jdbc.update("UPDATE mkt_consents SET status = 'GRANTED' WHERE patient_id = ?", p.getId()))
				.hasMessageContaining("cannot be changed");
		send(owner, get("/api/v1/marketing/audit?patientId=" + p.getId()), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.length()").value(3));
		send(front, get("/api/v1/marketing/audit"), null).andExpect(status().isForbidden());
		send(owner, get("/api/v1/marketing/consent?q=ana lopez"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.length()").value(1));
	}

	@Test
	void smsCampaignChecksEveryoneAndSendsOnlyToThoseAllowed() throws Exception {
		Patient ok = patient("Ana Allowed", "512-555-0201", null, Lifecycle.PATIENT);
		Patient noConsent = patient("Ben NoConsent", "512-555-0202", null, Lifecycle.PATIENT);
		Patient optedOut = patient("Cy OptedOut", "512-555-0203", null, Lifecycle.LEAD);
		Patient dnc = patient("Di DoNotContact", "512-555-0204", null, Lifecycle.PATIENT);
		Patient dup = patient("Ed SamePhone", "512-555-0201", null, Lifecycle.PATIENT);
		Patient noPhone = patient("Flo NoPhone", null, null, Lifecycle.PATIENT);
		grantMarketing(ok.getId(), "SMS");
		grantMarketing(optedOut.getId(), "SMS");
		grantMarketing(dup.getId(), "SMS");
		dnc.setDoNotContact(true);
		patients.saveAndFlush(dnc);
		send(owner, post("/api/v1/marketing/opt-outs"), "{\"channel\":\"SMS\",\"contact\":\"(512) 555-0203\",\"reason\":\"Asked by phone\"}")
				.andExpect(status().isCreated());

		UUID aud = audience();
		send(owner, post("/api/v1/marketing/audiences/preview"), "{\"tag\":\"" + tag + "\"}").andExpect(status().isOk())
				.andExpect(jsonPath("$.count").value(6)).andExpect(jsonPath("$.withMobile").value(5));

		// A care message must not promote anything; only safe merge fields are allowed.
		send(owner, post("/api/v1/marketing/content-check"), """
				{"channel":"SMS","purpose":"CARE","body":"Hi {{firstName}}, 20% off whitening! Your diabetes results: {{dateOfBirth}}"}
				""").andExpect(status().isOk())
				.andExpect(jsonPath("$.issues[?(@.message =~ /.*not allowed.*/)]").exists())
				.andExpect(jsonPath("$.issues[?(@.message =~ /.*reads like marketing.*/)]").exists())
				.andExpect(jsonPath("$.issues[?(@.message =~ /.*health information.*/)]").exists());

		UUID c = campaign(aud, "SMS", "MARKETING", null, "Hi {{firstName}}, spring check-ups are open at {{practiceName}}. Call to book.");
		JsonNode check = body(send(owner, post("/api/v1/marketing/campaigns/" + c + "/check"), null).andExpect(status().isOk()));
		assertThat(check.get("total").asLong()).isEqualTo(6);
		assertThat(check.get("willSend").asLong()).isEqualTo(1);
		assertThat(check.get("skipped").asLong()).isEqualTo(5);
		assertThat(check.get("blockers")).isEmpty();
		assertThat(check.get("preview").asText()).startsWith("Hi Maria, spring check-ups are open at Sunrise Clinic.")
				.endsWith("Reply STOP to opt out.");
		List<String> reasons = check.get("reasons").findValuesAsText("reason");
		assertThat(reasons).contains("No written consent for marketing texts", "Do not contact is set on the record", "No mobile number",
				"Same mobile number already gets this message");
		assertThat(reasons.stream().anyMatch(r -> r.startsWith("Opted out of texts"))).isTrue();

		send(owner, post("/api/v1/marketing/campaigns/" + c + "/send"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("SENT")).andExpect(jsonPath("$.stats.sent").value(1))
				.andExpect(jsonPath("$.stats.skipped").value(5));
		verify(sms, times(1)).send(eq(org), any(), any(), eq("512-555-0201"), contains("Reply STOP to opt out."), any());
		send(owner, post("/api/v1/marketing/campaigns/" + c + "/send"), null).andExpect(status().isConflict());
		send(owner, put("/api/v1/marketing/campaigns/" + c), "{\"name\":\"x\",\"channel\":\"SMS\",\"purpose\":\"CARE\",\"body\":\"x\"}")
				.andExpect(status().isConflict());
		send(owner, delete("/api/v1/marketing/campaigns/" + c), null).andExpect(status().isConflict());

		// Results: a visit booked after the message counts for the campaign.
		Appointment a = new Appointment();
		a.setOrganizationId(org);
		a.setPatientId(ok.getId());
		a.setTitle("Check-up");
		a.setStatus(AppointmentStatus.SCHEDULED);
		a.setStartsAt(Instant.now().plus(3, ChronoUnit.DAYS));
		appointments.saveAndFlush(a);
		send(owner, get("/api/v1/marketing/campaigns/" + c), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.campaign.stats.booked").value(1))
				.andExpect(jsonPath("$.sends.length()").value(6))
				.andExpect(jsonPath("$.sends[?(@.status == 'SENT')].booked").value(true))
				.andExpect(jsonPath("$.sends[?(@.status == 'SENT')].contact").value("***-***-0201"));
		send(owner, get("/api/v1/marketing/overview"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.sent30").value(1)).andExpect(jsonPath("$.booked30").value(1));
	}

	@Test
	void textsWaitForQuietHoursAndAreRecheckedBeforeSending() throws Exception {
		settings(zoneAtHour(3), true);
		Patient p = patient("Gia Night", "512-555-0301", null, Lifecycle.PATIENT);
		p.setConsentSms(true);
		patients.saveAndFlush(p);
		Patient q = patient("Hal Night", "512-555-0302", null, Lifecycle.PATIENT);
		q.setConsentSms(true);
		patients.saveAndFlush(q);
		UUID c = campaign(audience(), "SMS", "CARE", null, "Hi {{firstName}}, our office is closed Monday.");
		send(owner, post("/api/v1/marketing/campaigns/" + c + "/check"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.willWait").value(2)).andExpect(jsonPath("$.willSend").value(0));
		send(owner, post("/api/v1/marketing/campaigns/" + c + "/send"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.stats.waiting").value(2));
		verify(sms, never()).send(any(), any(), any(), any(), any(), any());

		// Hal replies STOP before the morning: his text must not go out.
		send(owner, post("/api/v1/marketing/opt-outs"), "{\"channel\":\"SMS\",\"contact\":\"5125550302\"}").andExpect(status().isCreated());
		Instant morning = jdbc.queryForObject("SELECT max(send_after) FROM mkt_sends WHERE source_id = ?", java.sql.Timestamp.class, c).toInstant();
		dispatcher.sendDue(morning.plusSeconds(60));
		verify(sms, times(1)).send(any(), eq(p.getId()), any(), any(), any(), any());
		verify(sms, never()).send(any(), eq(q.getId()), any(), any(), any(), any());
		send(owner, get("/api/v1/marketing/campaigns/" + c), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.campaign.stats.sent").value(1)).andExpect(jsonPath("$.campaign.stats.skipped").value(1));
	}

	@Test
	void emailsNeedTheAddressAndUnsubscribeWorksWithoutSignIn() throws Exception {
		settings(zoneAtHour(12), false);
		Patient p = patient("Ivy Mail", null, "ivy@example.test", Lifecycle.PATIENT);
		grantMarketing(p.getId(), "EMAIL");
		UUID aud = audience();
		UUID c = campaign(aud, "EMAIL", "MARKETING", "News from {{practiceName}}", "Hi {{firstName}}, we added Saturday hours.");
		send(owner, post("/api/v1/marketing/campaigns/" + c + "/check"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.blockers[0]").value(containsString("mailing address")));
		send(owner, post("/api/v1/marketing/campaigns/" + c + "/send"), null).andExpect(status().isBadRequest());

		settings(zoneAtHour(12), true);
		send(owner, post("/api/v1/marketing/campaigns/" + c + "/send"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.stats.sent").value(1));
		verify(mail).send(eq("ivy@example.test"), eq("Sunrise Clinic"), any(), eq("News from Sunrise Clinic"),
				contains("1 Main St, Austin, TX 78701"), contains("Unsubscribe"), contains("/api/v1/public/mkt/unsubscribe/"));
		String token = jdbc.queryForObject("SELECT token FROM mkt_sends WHERE source_id = ?", String.class, c);

		send(null, get("/api/v1/public/mkt/prefs/" + token), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.practiceName").value("Sunrise Clinic"))
				.andExpect(jsonPath("$.contact").value("i***@example.test"))
				.andExpect(jsonPath("$.marketingOn").value(true));
		send(null, get("/api/v1/public/mkt/prefs/not-a-real-token-at-all"), null).andExpect(status().isNotFound());
		send(null, post("/api/v1/public/mkt/prefs/" + token), "{\"choice\":\"MARKETING\"}").andExpect(status().isOk())
				.andExpect(jsonPath("$.marketingOn").value(false)).andExpect(jsonPath("$.allOn").value(true));
		send(owner, get("/api/v1/marketing/consent/patients/" + p.getId()), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.current.emailMarketing").value("OPTED_OUT"));

		UUID c2 = campaign(aud, "EMAIL", "MARKETING", "More news", "Hi {{firstName}}, more news.");
		send(owner, post("/api/v1/marketing/campaigns/" + c2 + "/check"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.willSend").value(0))
				.andExpect(jsonPath("$.rows[0].reason").value(startsWith("Unsubscribed")));

		// The patient can change their mind from the same page.
		send(null, post("/api/v1/public/mkt/prefs/" + token), "{\"choice\":\"RESUBSCRIBE\"}").andExpect(status().isOk())
				.andExpect(jsonPath("$.marketingOn").value(true));
		// One-click unsubscribe from the email program's button.
		send(null, post("/api/v1/public/mkt/unsubscribe/" + token), null).andExpect(status().isNoContent());
		send(null, get("/api/v1/public/mkt/prefs/" + token), null).andExpect(jsonPath("$.marketingOn").value(false));
	}

	@Test
	void stopQuitAndOtherWordsOptOutAndStartOptsBackIn() throws Exception {
		Patient p = patient("Jo Texter", "512-555-0401", null, Lifecycle.PATIENT);
		p.setConsentSms(true);
		p.setSmsReminders(true);
		patients.saveAndFlush(p);
		assertThat(KeywordService.classify("  quit! ")).isEqualTo("OPT_OUT");
		assertThat(KeywordService.classify("Opt out")).isEqualTo("OPT_OUT");
		assertThat(KeywordService.classify("Revoke")).isEqualTo("OPT_OUT");
		assertThat(KeywordService.classify("stop the madness at the office")).isNull();

		inbound("+1 512 555 0401", "Quit");
		keywords.processInbound();
		Patient after = patients.findById(p.getId()).orElseThrow();
		assertThat(after.isConsentSms()).isFalse();
		assertThat(after.isSmsReminders()).isFalse();
		verify(sms).send(eq(org), eq(p.getId()), any(), any(), contains("unsubscribed"), any());
		send(owner, get("/api/v1/marketing/opt-outs"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$[?(@.contact == '5125550401')].source").value("SMS_KEYWORD"));
		// Staff cannot opt them back in by themselves.
		send(owner, post("/api/v1/marketing/consent/patients/" + p.getId()), """
				{"channel":"SMS","purpose":"CARE","status":"GRANTED","source":"STAFF"}
				""").andExpect(status().isConflict());
		// Handled once only.
		keywords.processInbound();
		verify(sms, times(1)).send(any(), any(), any(), any(), any(), any());

		inbound("5125550401", "START");
		keywords.processInbound();
		assertThat(patients.findById(p.getId()).orElseThrow().isConsentSms()).isTrue();
		send(owner, get("/api/v1/marketing/opt-outs"), null).andExpect(jsonPath("$[?(@.contact == '5125550401')]").isEmpty());

		inbound("5125550401", "help");
		keywords.processInbound();
		verify(sms).send(any(), any(), any(), any(), contains("For help"), any());
	}

	void inbound(String phone, String text) {
		PhoneMessage m = new PhoneMessage();
		m.setOrganizationId(org);
		m.setPhone(phone);
		m.setPhoneNormalized(phone.replaceAll("[^0-9]", "").substring(phone.replaceAll("[^0-9]", "").length() - 10));
		m.setDirection("IN");
		m.setBody(text);
		m.setStatus("RECEIVED");
		messages.saveAndFlush(m);
	}

	@Test
	void reviewRequestsGoToEveryoneWithTheSamePublicLink() throws Exception {
		Patient p = patient("Kim Review", "512-555-0501", null, Lifecycle.PATIENT);
		p.setConsentSms(true);
		patients.saveAndFlush(p);
		Patient lead = patient("Lee Lead", "512-555-0502", null, Lifecycle.LEAD);
		lead.setConsentSms(true);
		patients.saveAndFlush(lead);
		String req = "{\"channel\":\"SMS\",\"patientIds\":[\"%s\",\"%s\"]}".formatted(p.getId(), lead.getId());
		send(front, post("/api/v1/marketing/reviews/request"), req).andExpect(status().isBadRequest());
		send(owner, put("/api/v1/marketing/settings"), """
				{"senderName":"Sunrise Clinic","street":"1 Main St","city":"Austin","state":"TX","zip":"78701",
				 "timezone":"%s","reviewUrl":"https://g.page/r/sunrise/review"}
				""".formatted(zoneAtHour(12))).andExpect(status().isOk());

		JsonNode res = body(send(front, post("/api/v1/marketing/reviews/request"), req).andExpect(status().isOk()));
		assertThat(res.get("sent").asLong()).isEqualTo(1);
		assertThat(res.get("rows").findValuesAsText("reason")).contains("Still a lead, not a patient");
		verify(sms).send(any(), eq(p.getId()), any(), any(), contains("/r/"), any());
		String token = jdbc.queryForObject("SELECT token FROM mkt_review_requests WHERE patient_id = ?", String.class, p.getId());

		send(null, get("/api/v1/public/mkt/review/" + token), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.rated").value(false))
				.andExpect(jsonPath("$.reviewUrl").value("https://g.page/r/sunrise/review"));
		send(null, post("/api/v1/public/mkt/review/" + token), "{\"rating\":9}").andExpect(status().isBadRequest());
		// A low rating still gets the public link (no review gating) and opens a follow-up.
		send(null, post("/api/v1/public/mkt/review/" + token), "{\"rating\":2,\"feedback\":\"Long wait\"}").andExpect(status().isOk())
				.andExpect(jsonPath("$.reviewUrl").value("https://g.page/r/sunrise/review"));
		send(null, post("/api/v1/public/mkt/review/" + token + "/clicked"), null).andExpect(status().isNoContent());
		JsonNode sum = body(send(front, get("/api/v1/marketing/reviews"), null).andExpect(status().isOk()));
		assertThat(sum.get("openFollowUps").asLong()).isEqualTo(1);
		assertThat(sum.get("clickedReview").asLong()).isEqualTo(1);
		assertThat(sum.get("average").asDouble()).isEqualTo(2.0);
		String rid = sum.get("rows").findValues("rating").size() > 0 ? jdbc.queryForObject(
				"SELECT id::text FROM mkt_review_requests WHERE token = ?", String.class, token) : null;
		send(front, post("/api/v1/marketing/reviews/" + rid + "/follow-up"), "{\"status\":\"DONE\",\"note\":\"Called, apologised\"}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.followUp").value("DONE"));

		// Not asked twice within 90 days.
		JsonNode again = body(send(front, post("/api/v1/marketing/reviews/request"),
				"{\"channel\":\"SMS\",\"patientIds\":[\"%s\"]}".formatted(p.getId())).andExpect(status().isOk()));
		assertThat(again.get("sent").asLong()).isZero();

		send(front, post("/api/v1/marketing/reviews/reply-check"), "{\"text\":\"Sorry your visit was slow, we will check your chart.\"}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.issues[0].level").value("ERROR"));
		send(front, post("/api/v1/marketing/reviews/reply-check"), "{\"text\":\"Thank you for the feedback. Please call our office so we can talk.\"}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.issues[0].level").value("OK"));
		// Front desk has review requests but not campaigns.
		send(front, get("/api/v1/marketing/campaigns"), null).andExpect(status().isForbidden());
	}

	@Test
	void aLongDeliveryErrorIsStoredWithoutBreakingTheRequest() throws Exception {
		Patient p = patient("Lou Fail", "512-555-0511", null, Lifecycle.PATIENT);
		p.setConsentSms(true);
		patients.saveAndFlush(p);
		send(owner, put("/api/v1/marketing/settings"), """
				{"senderName":"Sunrise Clinic","street":"1 Main St","city":"Austin","state":"TX","zip":"78701",
				 "timezone":"%s","reviewUrl":"https://g.page/r/sunrise/review"}
				""".formatted(zoneAtHour(12))).andExpect(status().isOk());
		when(sms.send(any(), any(), any(), any(), any(), any())).thenReturn(new SmsGateway.Result("FAILED", null, "x".repeat(400)));
		JsonNode res = body(send(front, post("/api/v1/marketing/reviews/request"),
				"{\"channel\":\"SMS\",\"patientIds\":[\"%s\"]}".formatted(p.getId())).andExpect(status().isOk()));
		assertThat(res.get("sent").asLong()).isZero();
		String reason = jdbc.queryForObject("SELECT skip_reason FROM mkt_review_requests WHERE patient_id = ?", String.class, p.getId());
		assertThat(reason.length()).isLessThanOrEqualTo(255);
	}

	@Test
	void providerOutreachFromNpiSearchToReferralPartner() throws Exception {
		NpiResult r = new NpiResult("1234567893", "Jane Smith", "MD", "Family Medicine", "Austin Family Care", "512-555-0600",
				null, "10 Oak St", "Austin", "TX", "78701", "Individual", false);
		when(npi.search(any())).thenReturn(List.of(r));
		send(owner, get("/api/v1/marketing/npi/search?specialty=Family Medicine"), null).andExpect(status().isBadRequest());
		send(owner, get("/api/v1/marketing/npi/search?specialty=Family Medicine&state=TX"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$[0].alreadyAdded").value(false));
		String add = json.writeValueAsString(java.util.Map.of("npi", "1234567893", "name", "Jane Smith", "credential", "MD",
				"specialty", "Family Medicine", "organizationName", "Austin Family Care", "city", "Austin", "state", "TX"));
		UUID id = UUID.fromString(body(send(owner, post("/api/v1/marketing/provider-leads"), add).andExpect(status().isCreated()))
				.get("id").asText());
		send(owner, post("/api/v1/marketing/provider-leads"), add).andExpect(status().isConflict());
		send(owner, get("/api/v1/marketing/npi/search?lastName=Smith&state=TX"), null).andExpect(jsonPath("$[0].alreadyAdded").value(true));

		send(owner, post("/api/v1/marketing/provider-leads/" + id + "/touches"), "{\"kind\":\"VISIT\",\"note\":\"Dropped off brochures\"}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.lead.stage").value("CONTACTED"))
				.andExpect(jsonPath("$.touches.length()").value(1));
		JsonNode conv = body(send(owner, post("/api/v1/marketing/provider-leads/" + id + "/convert"), null).andExpect(status().isOk()));
		assertThat(conv.get("stage").asText()).isEqualTo("REFERRING");
		UUID partner = UUID.fromString(conv.get("referralPartnerId").asText());
		assertThat(partners.findByIdAndOrganizationId(partner, org)).get().extracting(x -> x.getNpi()).isEqualTo("1234567893");
		send(owner, post("/api/v1/marketing/provider-leads/" + id + "/convert"), null).andExpect(status().isConflict());
		send(front, get("/api/v1/marketing/provider-leads"), null).andExpect(status().isForbidden());
	}

	@Test
	void automationsMessageEachPersonOnceAndFollowConsent() throws Exception {
		Patient a = patient("Mo Lead", "512-555-0701", null, Lifecycle.LEAD);
		a.setConsentSms(true);
		patients.saveAndFlush(a);
		Patient b = patient("Ny Lead", "512-555-0702", null, Lifecycle.LEAD);
		patients.saveAndFlush(b);
		Patient fresh = patient("Oz Fresh", "512-555-0703", null, Lifecycle.LEAD);
		fresh.setConsentSms(true);
		patients.saveAndFlush(fresh);
		jdbc.update("UPDATE crm_patients SET created_at = now() - interval '5 days' WHERE id IN (?, ?)", a.getId(), b.getId());

		String body = """
				{"name":"Nudge new leads","triggerType":"LEAD_NOT_BOOKED","triggerDays":3,"channel":"SMS","purpose":"CARE",
				 "body":"Hi {{firstName}}, this is {{practiceName}}. Reply or call us to book your first visit.","active":%s}""";
		send(owner, post("/api/v1/marketing/automations"), body.formatted("true").replace("Reply or call", "Get 20% off. Call"))
				.andExpect(status().isBadRequest());
		UUID id = UUID.fromString(body(send(owner, post("/api/v1/marketing/automations"), body.formatted("false"))
				.andExpect(status().isCreated())).get("id").asText());
		send(owner, post("/api/v1/marketing/automations/" + id + "/run"), null).andExpect(status().isConflict());
		send(owner, put("/api/v1/marketing/automations/" + id), body.formatted("true")).andExpect(status().isOk());
		send(owner, get("/api/v1/marketing/automations/" + id + "/preview"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.matches").value(2)).andExpect(jsonPath("$.eligible").value(1));
		send(owner, post("/api/v1/marketing/automations/" + id + "/run"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.matched").value(2)).andExpect(jsonPath("$.sent").value(1)).andExpect(jsonPath("$.skipped").value(1));
		send(owner, post("/api/v1/marketing/automations/" + id + "/run"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.matched").value(0));
		verify(sms, times(1)).send(any(), eq(a.getId()), any(), any(), any(), any());
		send(owner, get("/api/v1/marketing/automations/" + id + "/runs"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.length()").value(2));
		send(owner, post("/api/v1/marketing/automations"), """
				{"name":"Birthday","triggerType":"BIRTHDAY","triggerDays":0,"channel":"SMS","purpose":"CARE","body":"Happy birthday!"}
				""").andExpect(status().isBadRequest());
	}

	@Test
	void socialPostsAboutPatientsNeedASignedRelease() throws Exception {
		String post = """
				{"body":"Meet our patient Sam, a success story!","networks":["FACEBOOK"],"status":"SCHEDULED",
				 "scheduledFor":"2030-01-01T15:00:00Z","patientPhotoRelease":%s}""";
		send(owner, post("/api/v1/marketing/social-posts"), post.formatted("false")).andExpect(status().isBadRequest());
		send(owner, post("/api/v1/marketing/social-posts"), post.formatted("false").replace("SCHEDULED", "DRAFT"))
				.andExpect(status().isCreated()).andExpect(jsonPath("$.issues[0].level").value("ERROR"));
		UUID id = UUID.fromString(body(send(owner, post("/api/v1/marketing/social-posts"), post.formatted("true"))
				.andExpect(status().isCreated())).get("id").asText());
		send(owner, put("/api/v1/marketing/social-posts/" + id), post.formatted("true").replace("SCHEDULED", "POSTED"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.postedAt").exists());
		send(owner, get("/api/v1/marketing/social-posts"), null).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2));
		send(front, get("/api/v1/marketing/social-posts"), null).andExpect(status().isForbidden());
		send(owner, delete("/api/v1/marketing/social-posts/" + id), null).andExpect(status().isNoContent());
	}

	@Test
	void anotherPracticeCannotSeeOrUseThisPracticesRecords() throws Exception {
		Patient p = patient("Pat Private", "512-555-0801", null, Lifecycle.PATIENT);
		UUID other = practice(1).getId();
		Cookie stranger = memberSession(other, "OWNER");
		send(stranger, get("/api/v1/marketing/consent/patients/" + p.getId()), null).andExpect(status().isNotFound());
		UUID aud = audience();
		send(stranger, put("/api/v1/marketing/audiences/" + aud), "{\"name\":\"x\",\"filters\":{}}").andExpect(status().isNotFound());
		send(stranger, get("/api/v1/marketing/consent"), null).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
	}
}
