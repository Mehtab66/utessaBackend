package com.crm.crm_backend.crm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.crm.application.ReferralReminders;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

/** Referral reports and the steps a practice names itself (Phase 6). */
@AutoConfigureMockMvc
class ReferralReportIntegrationTest extends BillingIntegrationTestBase {

	private static final String R = "/api/v1/crm/referrals";
	private static final String REPORT = "/api/v1/crm/referral-reports";
	private static final String STEPS = R + "/private-steps";

	@Autowired
	MockMvc mvc;
	@Autowired
	ObjectMapper json;
	@Autowired
	JdbcTemplate jdbc;
	@Autowired
	ReferralReminders reminders;

	private final LocalDate today = LocalDate.now();
	private UUID org;
	private Cookie owner;
	private int phone = 1000;

	@BeforeEach
	void setUp() {
		org = practice(1).getId();
		owner = memberSession(org, "OWNER");
	}

	// ── sources ─────────────────────────────────────────────────────────

	@Test
	void sourcesCountWhatHappenedToEachOfficesPatients() throws Exception {
		UUID clinic = partner("Lake Clinic", "1111111111");
		UUID quiet = partner("Quiet Clinic", null);
		UUID seen = incoming("Ann", clinic, "\"insurancePayer\":\"Aetna\",\"referringProviderName\":\"Dr. Patel\"");
		book(seen);
		step(seen, "seen", "{}");
		book(incoming("Ben", clinic, "\"insurancePayer\":\"AETNA\""));
		UUID lost = incoming("Cal", clinic, "\"insurancePayer\":\"Cigna\"");
		step(lost, "decline", "{\"reason\":\"Insurance not accepted\"}");
		step(incoming("Dup", clinic, null), "decline", "{\"reason\":\"Duplicate referral\"}"); // never a patient to see
		incoming("Eve", null, "\"officeName\":\"Typed Office\"");
		incoming("Fay", null, "\"officeName\":\"TYPED OFFICE\"");
		move(incoming("Old", clinic, null), 40);
		move(incoming("Gone", quiet, null), 40);

		JsonNode r = report(30);
		assertThat(r.at("/received/count").asInt()).isEqualTo(5);
		assertThat(r.at("/received/previous").asInt()).isEqualTo(2);
		JsonNode office = r.at("/sources/office");
		assertThat(office).hasSize(3);
		JsonNode lake = office.get(0);
		assertThat(lake.path("label").asText()).isEqualTo("Lake Clinic");
		assertThat(numbers(lake, "count", "previous", "booked", "seen", "lost", "declined")).containsExactly(3, 1, 2, 1, 1, 1);
		assertThat(lake.path("scheduleDays").isNull()).isFalse();
		assertThat(office.get(1).path("count").asInt()).isEqualTo(2); // the same typed office in capital letters
		// An office that stopped sending is still there
		assertThat(office.get(2).path("label").asText()).isEqualTo("Quiet Clinic");
		assertThat(numbers(office.get(2), "count", "previous")).containsExactly(0, 1);

		assertThat(line(r.at("/sources/insurance"), "Aetna", "AETNA").path("count").asInt()).isEqualTo(2);
		assertThat(line(r.at("/sources/doctor"), "Not entered").path("count").asInt()).isEqualTo(4);
		assertThat(line(r.at("/sources/how"), "Entered by your team").path("count").asInt()).isEqualTo(5);
		assertThat(r.path("months")).hasSize(12);
		assertThat(r.at("/months/11/month").asText()).isEqualTo(YearMonth.now().toString());

		// The dashboard uses the same rule: 2 of the last 90 days' 7 are booked
		JsonNode d = ok(get(R + "/dashboard"), null);
		assertThat(d.path("receivedCount").asInt()).isEqualTo(7);
		assertThat(d.path("bookedPercent").asInt()).isEqualTo(29);
	}

	@Test
	void averagesUseTheTimesOfTheStepsAndNotTheUpgradeLines() throws Exception {
		UUID a = incoming("Ann", null, null);
		book(a);
		UUID old = incoming("Old", null, null);
		book(old);
		jdbc.update("UPDATE crm_referrals SET created_at = created_at - INTERVAL '4 days' WHERE id = ?", a);
		jdbc.update("UPDATE crm_referral_events SET created_at = created_at - INTERVAL '2 days' WHERE referral_id = ? AND to_status = 'INSURANCE_VERIFICATION'", a);
		jdbc.update("UPDATE crm_referrals SET created_at = created_at - INTERVAL '300 days' WHERE id = ?", old);
		jdbc.update("UPDATE crm_referral_events SET source = 'UPGRADE' WHERE referral_id = ?", old);
		JsonNode all = report(30).path("received");
		assertThat(all.path("replyDays").asDouble()).isEqualTo(2.0);
		assertThat(all.path("scheduleDays").asDouble()).isEqualTo(4.0);
		assertThat(all.path("booked").asInt()).isEqualTo(2);
	}

	// ── where we send ───────────────────────────────────────────────────

	@Test
	void aDeclinedPatientWhoWentToAnotherOfficeIsNotLost() throws Exception {
		UUID heart = partner("Heart Center", null);
		UUID second = partner("Second Heart", null);
		outgoing("Draft", heart); // never sent: not counted
		UUID first = sent("Maria", heart);
		answer(first, "DECLINED", ",\"reason\":\"Not accepting new patients\"");
		UUID copy = id(ok(post(R + "/" + first + "/resend"), "{\"partnerId\":\"" + second + "\"}"));
		step(copy, "sent-another-way", "{\"how\":\"PHONE\"}");
		answer(copy, "SCHEDULED", ",\"appointmentAt\":\"" + Instant.now().plus(3, ChronoUnit.DAYS) + "\"");
		UUID stuck = sent("Omar", heart);
		answer(stuck, "DECLINED", ",\"reason\":\"Insurance not accepted\"");
		UUID gone = sent("Zoe", heart);
		step(gone, "cancel", "{\"reason\":\"Patient chose another office\"}");

		JsonNode r = report(30);
		assertThat(numbers(r.path("sent"), "count", "booked", "lost", "declined")).containsExactly(4, 1, 1, 2);
		assertThat(numbers(line(r.at("/destinations/office"), "Heart Center"), "count", "booked", "lost", "declined")).containsExactly(3, 0, 1, 2);
		assertThat(numbers(line(r.at("/destinations/office"), "Second Heart"), "count", "booked")).containsExactly(1, 1);

		// Open ones first: they can still be saved
		assertThat(r.path("lost")).hasSize(2);
		assertThat(r.at("/lost/0/id").asText()).isEqualTo(stuck.toString());
		assertThat(r.at("/lost/0/open").asBoolean()).isTrue();
		assertThat(r.at("/lost/0/reason").asText()).isEqualTo("Insurance not accepted");
		assertThat(r.at("/lost/1/patientName").asText()).isEqualTo("Zoe Poe");
		assertThat(r.at("/lost/1/open").asBoolean()).isFalse();
		assertThat(r.at("/lost/1/reason").asText()).isEqualTo("Patient chose another office");
	}

	// ── outreach ────────────────────────────────────────────────────────

	@Test
	void outreachShowsReferralsBeforeAndAfterTheFirstContact() throws Exception {
		UUID clinic = partner("Lake Clinic", "1111111111");
		UUID linked = partner("Linked Clinic", null);
		lead("Dr. Patel", "1111111111", null, 10, "VISIT", "CALL");
		lead("Dr. Link", null, linked, 5, "VISIT");
		lead("Dr. Unknown", null, null, 5, "CALL");
		lead("Dr. Note", "2222222222", null, 5, "NOTE"); // a note is not a contact
		lead("Dr. Long Ago", "3333333333", null, 200, "VISIT");
		move(incoming("One", clinic, null), 20);
		move(incoming("Far", clinic, null), 150);
		UUID two = incoming("Two", clinic, null);
		book(two);
		incoming("Three", null, "\"referringProviderName\":\"Dr. Patel\",\"referringProviderNpi\":\"1111111111\"");
		incoming("Four", linked, null);

		JsonNode o = ok(range(get(REPORT + "/outreach"), 30), null);
		assertThat(o).hasSize(3);
		JsonNode patel = o.get(0);
		assertThat(patel.path("name").asText()).isEqualTo("Dr. Patel");
		assertThat(numbers(patel, "visits", "otherContacts", "before", "after", "daysAfter", "booked")).containsExactly(1, 1, 1, 2, 11, 1);
		assertThat(numbers(o.get(1), "before", "after")).containsExactly(0, 1);
		assertThat(o.get(2).path("name").asText()).isEqualTo("Dr. Unknown");
		assertThat(o.get(2).path("after").isNull()).isTrue();
	}

	@Test
	void reportsNeedTheRightRoleThePaidPlanAndRealDates() throws Exception {
		incoming("Ann", null, null);
		refused(400, get(REPORT).param("from", today.toString()).param("to", today.minusDays(1).toString()), null);
		refused(400, get(REPORT).param("from", today.minusYears(3).toString()).param("to", today.toString()), null);

		// Another practice sees nothing of ours
		UUID otherOrg = practice(1).getId();
		Cookie mine = owner;
		owner = memberSession(otherOrg, "OWNER");
		assertThat(report(30).at("/received/count").asInt()).isZero();
		owner = memberSession(org, "BILLING");
		refused(403, range(get(REPORT), 30), null);
		owner = memberSession(org, "OUTREACH");
		refused(403, range(get(REPORT + "/outreach"), 30), null); // has outreach, but not referrals

		// A free account has the referral pages and private steps, but no reports
		UUID free = practice(60).getId();
		jdbc.update("UPDATE organizations SET referrals_free = TRUE WHERE id = ?", free);
		owner = memberSession(free, "OWNER");
		ok(get(STEPS), null);
		assertThat(call(range(get(REPORT), 30), null).getStatus()).isBetween(400, 499);
		owner = mine;
		ok(range(get(REPORT), 30), null);
	}

	// ── private steps ───────────────────────────────────────────────────

	@Test
	void privateStepShowsAsNextStepAndEndsWithTheStatus() throws Exception {
		JsonNode steps = ok(put(STEPS), "{\"steps\":[{\"name\":\"Waiting for MRI\",\"dueDays\":3},{\"name\":\"Doctor checks the file\"}]}");
		UUID mri = id(steps.get(0));
		UUID file = id(steps.get(1));
		UUID r = incoming("Ann", null, null);
		step(r, "accept", "{}");
		String due = referral(r).path("dueOn").asText();

		choose(r, mri);
		JsonNode now = referral(r);
		assertThat(now.path("nextStep").asText()).isEqualTo("Waiting for MRI");
		assertThat(now.path("privateStepId").asText()).isEqualTo(mri.toString());
		assertThat(now.path("status").asText()).isEqualTo("INSURANCE_VERIFICATION");
		assertThat(LocalDate.parse(now.path("dueOn").asText())).isAfterOrEqualTo(today.plusDays(3));
		assertThat(ok(get(R + "/" + r + "/timeline"), null).toString()).contains("Private step: Waiting for MRI");
		assertThat(ok(get(STEPS), null).at("/0/used").asInt()).isEqualTo(1);

		// Late: the same reminder task as every other step
		jdbc.update("UPDATE crm_referrals SET due_on = CURRENT_DATE - 1 WHERE id = ?", r);
		reminders.run();
		assertThat(jdbc.queryForList("SELECT title FROM crm_tasks WHERE referral_id = ?", String.class, r)).anyMatch(t -> t.contains("Waiting for MRI (late)"));

		// A step without days goes back to the normal date
		choose(r, file);
		assertThat(referral(r).path("dueOn").asText()).isEqualTo(due);

		// Renamed everywhere, and removed from the referral when it is deleted
		ok(put(STEPS), "{\"steps\":[{\"id\":\"" + file + "\",\"name\":\"Doctor reads the file\"}]}");
		assertThat(referral(r).path("privateStep").asText()).isEqualTo("Doctor reads the file");
		step(r, "insurance", "{\"insuranceStatus\":\"ACTIVE\",\"authorizationStatus\":\"NOT_NEEDED\"}");
		assertThat(referral(r).path("privateStep").isNull()).isTrue();
		assertThat(referral(r).path("nextStep").asText()).isEqualTo("Call the patient");
		choose(r, file);
		assertThat(ok(put(STEPS), "{\"steps\":[]}")).isEmpty();
		assertThat(referral(r).path("privateStepId").isNull()).isTrue();
	}

	@Test
	void privateStepsAreOnlyForOpenIncomingReferralsOfThisPractice() throws Exception {
		refused(400, put(STEPS), "{\"steps\":[{\"name\":\" \"}]}");
		refused(400, put(STEPS), "{\"steps\":[{\"name\":\"Same\"},{\"name\":\"same\"}]}");
		refused(400, put(STEPS), "{\"steps\":[{\"name\":\"Zero days\",\"dueDays\":0}]}");
		UUID step = id(ok(put(STEPS), "{\"steps\":[{\"name\":\"Ours\"}]}").get(0));
		UUID in = incoming("Ann", null, null);
		UUID out = outgoing("Ben", partner("Heart", null));
		UUID closed = incoming("Cal", null, null);
		step(closed, "decline", "{\"reason\":\"Other\"}");
		refused(400, post(R + "/private-step"), "{\"ids\":[\"" + in + "\",\"" + out + "\"],\"stepId\":\"" + step + "\"}");
		assertThat(referral(in).path("privateStep").isNull()).isTrue(); // all or nothing
		refused(409, post(R + "/private-step"), "{\"ids\":[\"" + closed + "\"],\"stepId\":\"" + step + "\"}");

		Cookie mine = owner;
		owner = memberSession(org, "FRONT");
		refused(403, put(STEPS), "{\"steps\":[]}");
		choose(in, step); // staff may use the steps
		owner = memberSession(practice(1).getId(), "OWNER");
		assertThat(ok(get(STEPS), null)).isEmpty();
		ok(put(STEPS), "{\"steps\":[{\"id\":\"" + step + "\",\"name\":\"Stolen\"}]}");
		refused(404, post(R + "/private-step"), "{\"ids\":[\"" + in + "\"],\"stepId\":null}");
		owner = mine;
		assertThat(referral(in).path("privateStep").asText()).isEqualTo("Ours");
	}

	// ── helpers ─────────────────────────────────────────────────────────

	private UUID partner(String name, String npi) throws Exception {
		return id(ok(post("/api/v1/crm/referral-partners"), "{\"name\":\"" + name + "\"" + (npi == null ? "" : ",\"npi\":\"" + npi + "\"") + "}"));
	}

	private UUID referralOf(String direction, String first, UUID partner, String extra) throws Exception {
		return id(ok(post(R), "{\"direction\":\"" + direction + "\",\"patientFirstName\":\"" + first + "\",\"patientLastName\":\"Poe\",\"patientPhone\":\"512555" + phone++
				+ "\",\"serviceRequested\":\"Cardiology\",\"reason\":\"Chest pain\"" + (partner == null ? "" : ",\"referralPartnerId\":\"" + partner + "\"")
				+ (extra == null ? "" : "," + extra) + "}"));
	}

	private UUID incoming(String first, UUID partner, String extra) throws Exception {
		return referralOf("INBOUND", first, partner, extra);
	}

	private UUID outgoing(String first, UUID partner) throws Exception {
		UUID patient = id(ok(post("/api/v1/crm/patients"), "{\"firstName\":\"" + first + "\",\"lastName\":\"Poe\",\"phone\":\"512555" + phone++ + "\"}"));
		return referralOf("OUTBOUND", first, partner, "\"patientId\":\"" + patient + "\"");
	}

	private UUID sent(String first, UUID partner) throws Exception {
		UUID id = outgoing(first, partner);
		step(id, "sent-another-way", "{\"how\":\"PHONE\"}");
		return id;
	}

	private void answer(UUID id, String status, String extra) throws Exception {
		step(id, "answer", "{\"status\":\"" + status + "\",\"source\":\"STAFF_CALL\"" + extra + "}");
	}

	private void book(UUID id) throws Exception {
		step(id, "accept", "{}");
		step(id, "insurance", "{\"insuranceStatus\":\"ACTIVE\",\"authorizationStatus\":\"NOT_NEEDED\"}");
		step(id, "schedule", "{\"appointmentAt\":\"" + Instant.now().plus(2, ChronoUnit.DAYS) + "\"}");
	}

	private void choose(UUID id, UUID step) throws Exception {
		ok(post(R + "/private-step"), "{\"ids\":[\"" + id + "\"],\"stepId\":\"" + step + "\"}");
	}

	private void move(UUID id, int daysAgo) {
		jdbc.update("UPDATE crm_referrals SET received_on = ? WHERE id = ?", today.minusDays(daysAgo), id);
	}

	private void lead(String name, String npi, UUID partner, int daysAgo, String... contacts) {
		UUID id = UUID.randomUUID();
		jdbc.update("INSERT INTO mkt_provider_leads (id, organization_id, name, npi, referral_partner_id) VALUES (?, ?, ?, ?, ?)", id, org, name, npi, partner);
		for (String kind : contacts) {
			jdbc.update("INSERT INTO mkt_provider_touches (id, organization_id, lead_id, kind, created_at) VALUES (?, ?, ?, ?, ?)", UUID.randomUUID(), org, id, kind,
					java.sql.Timestamp.valueOf(today.minusDays(daysAgo).atTime(12, 0)));
		}
	}

	private JsonNode report(int days) throws Exception {
		return ok(range(get(REPORT), days), null);
	}

	private MockHttpServletRequestBuilder range(MockHttpServletRequestBuilder req, int days) {
		return req.param("from", today.minusDays(days - 1).toString()).param("to", today.toString());
	}

	private JsonNode referral(UUID id) throws Exception {
		return ok(get(R + "/" + id), null);
	}

	private void step(UUID id, String step, String body) throws Exception {
		ok(post(R + "/" + id + "/steps/" + step), body);
	}

	private static JsonNode line(JsonNode lines, String... labels) {
		for (JsonNode l : lines) {
			if (List.of(labels).contains(l.path("label").asText())) {
				return l;
			}
		}
		throw new AssertionError("No line " + List.of(labels) + " in " + lines);
	}

	private static List<Integer> numbers(JsonNode n, String... fields) {
		List<Integer> list = new ArrayList<>();
		for (String f : fields) {
			list.add(n.path(f).asInt(-1));
		}
		return list;
	}

	private static UUID id(JsonNode n) {
		return UUID.fromString(n.path("id").asText());
	}

	private MockHttpServletResponse call(MockHttpServletRequestBuilder req, String body) throws Exception {
		if (body != null) {
			req.contentType(MediaType.APPLICATION_JSON).content(body);
		}
		return mvc.perform(req.cookie(owner)).andReturn().getResponse();
	}

	private JsonNode ok(MockHttpServletRequestBuilder req, String body) throws Exception {
		MockHttpServletResponse res = call(req, body);
		assertThat(res.getStatus()).as(res.getContentAsString()).isBetween(200, 299);
		return res.getContentAsString().isEmpty() ? null : json.readTree(res.getContentAsString());
	}

	private void refused(int status, MockHttpServletRequestBuilder req, String body) throws Exception {
		MockHttpServletResponse res = call(req, body);
		assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(status);
	}
}
