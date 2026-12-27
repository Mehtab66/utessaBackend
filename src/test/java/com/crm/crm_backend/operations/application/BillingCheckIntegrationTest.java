package com.crm.crm_backend.operations.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.operations.domain.EmploymentStatus;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

/** The warning at booking: every colour, who sees what, and that it never stops a booking. */
@AutoConfigureMockMvc
class BillingCheckIntegrationTest extends BillingIntegrationTestBase {

	private static final String OPS = "/api/v1/operations/";
	private static final String VISITS = "/api/v1/crm/appointments";
	private static final LocalDate VISIT = LocalDate.now().plusDays(10);

	@Autowired
	MockMvc mvc;
	@Autowired
	ObjectMapper json;
	@Autowired
	StaffMemberRepository staff;
	@Autowired
	JdbcTemplate jdbc;
	@Autowired
	com.crm.crm_backend.billing.application.EntitlementService entitlements;

	UUID org;
	Cookie owner;
	Cookie desk;
	StaffMember smith;
	StaffMember lee;

	@BeforeEach
	void setUp() throws Exception {
		org = practice(2).getId();
		owner = memberSession(org, "OWNER");
		desk = memberSession(org, "FRONT");
		smith = provider(org, "Sam", "Smith");
		lee = provider(org, "Ann", "Lee");
	}

	private StaffMember provider(UUID practice, String first, String last) {
		StaffMember m = new StaffMember();
		m.setOrganizationId(practice);
		m.setFirstName(first);
		m.setLastName(last);
		m.setJobTitle("Physician");
		m.setCategory("Provider");
		m.setDesignation("MD");
		m.setProvider(true);
		m.setStatus(EmploymentStatus.ACTIVE);
		return TenantContext.callAs(practice, () -> staff.saveAndFlush(m));
	}

	private JsonNode call(Cookie who, MockHttpServletRequestBuilder request, Object body, int status) throws Exception {
		if (body != null) {
			request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
		}
		var res = mvc.perform(request.cookie(who)).andReturn().getResponse();
		String text = res.getContentAsString(StandardCharsets.UTF_8);
		assertThat(res.getStatus()).as(text).isEqualTo(status);
		return text.isEmpty() ? null : json.readTree(text);
	}

	private String payer(String shortName) throws Exception {
		for (JsonNode p : call(owner, get(OPS + "payers"), null, 200)) {
			if (shortName.equals(p.get("shortName").asText())) {
				return p.get("id").asText();
			}
		}
		throw new AssertionError(shortName);
	}

	private String enroll(StaffMember who, String payer, String status, Object... more) throws Exception {
		Map<String, Object> b = new HashMap<>(Map.of("staffId", who.getId(), "payerId", payer(payer), "status", status));
		for (int i = 0; i < more.length; i += 2) {
			b.put((String) more[i], more[i + 1]);
		}
		return call(owner, post(OPS + "enrollments"), b, 201).get(0).get("id").asText();
	}

	private String patient(String insurance, String plan) throws Exception {
		Map<String, Object> b = new HashMap<>(Map.of("firstName", "Maria", "lastName", "Test" + UUID.randomUUID().toString().substring(0, 6), "lifecycleStage", "PATIENT"));
		b.put("insurancePayer", insurance);
		b.put("insurancePlan", plan);
		return call(owner, post("/api/v1/crm/patients"), b, 201).get("id").asText();
	}

	private JsonNode check(Cookie who, String patient, String provider) throws Exception {
		return check(who, patient, provider, Map.of());
	}

	private JsonNode check(Cookie who, String patient, String provider, Map<String, Object> more) throws Exception {
		Map<String, Object> b = new HashMap<>(Map.of("patientId", patient, "visitOn", VISIT.toString()));
		b.put("providerName", provider);
		b.putAll(more);
		return call(who, post(VISITS + "/billing-check"), b, 200);
	}

	private void is(JsonNode a, String level, String words) {
		assertThat(a.get("level").asText()).as(a.toString()).isEqualTo(level);
		assertThat(a.get("message").asText()).contains(words);
	}

	private JsonNode book(Cookie who, String patient, String provider, int hour) throws Exception {
		return call(who, post(VISITS), Map.of("patientId", patient, "providerName", provider, "startsAt",
				Instant.now().truncatedTo(ChronoUnit.DAYS).plus(10, ChronoUnit.DAYS).plus(hour, ChronoUnit.HOURS).toString()), 201);
	}

	@Test
	void everyColour() throws Exception {
		String p = patient("aetna", null);
		// Nothing recorded yet: one hint for the person who can fix it, nothing for the front desk
		is(check(owner, p, "Dr. Sam Smith"), "SETUP", "Record your payer approvals");
		assertThat(check(desk, p, "Dr. Sam Smith").get("level").asText()).isEqualTo("NONE");

		enroll(lee, "Aetna", "Approved", "effectiveOn", VISIT.toString());
		JsonNode none = check(desk, p, "Dr. Sam Smith");
		is(none, "YELLOW", "No Aetna application on file for Sam Smith");
		assertThat(none.get("payer").asText()).isEqualTo("Aetna");
		assertThat(none.get("approved")).hasSize(1);
		assertThat(none.get("approved").get(0).get("name").asText()).isEqualTo("Dr. Ann Lee");
		// Approved from the day of the visit, and one day too late
		is(check(desk, p, "Dr. Ann Lee"), "GREEN", "Ann Lee is approved with Aetna since");
		is(check(desk, p, "ann lee", Map.of("visitOn", VISIT.minusDays(1).toString())), "YELLOW", "after this visit");

		String id = enroll(smith, "Aetna", "In process");
		is(check(desk, p, "Dr. Sam Smith"), "YELLOW", "application is not approved yet");
		for (String closed : new String[] { "Denied", "Terminated", "Not participating (by choice)" }) {
			jdbc.update("UPDATE ops_payer_enrollments SET status = ? WHERE id = ?", closed, UUID.fromString(id));
			JsonNode front = check(desk, p, "Dr. Sam Smith");
			is(front, "RED", "Sam Smith is not in network with Aetna.");
			// The front desk does not learn why
			assertThat(front.get("detail").isNull()).isTrue();
			assertThat(front.toString()).doesNotContain(closed);
			assertThat(check(owner, p, "Dr. Sam Smith").get("detail").asText()).contains(closed);
		}
		jdbc.update("UPDATE ops_payer_enrollments SET status = 'Approved' WHERE id = ?", UUID.fromString(id));
		is(check(desk, p, "Dr. Sam Smith"), "YELLOW", "start date is not recorded");
		jdbc.update("UPDATE ops_payer_enrollments SET effective_on = DATE '2020-01-01', recred_due = ? WHERE id = ?", java.sql.Date.valueOf(VISIT.minusDays(1)), UUID.fromString(id));
		is(check(desk, p, "Dr. Sam Smith"), "YELLOW", "re-credentialing is due");

		is(check(desk, p, "Dr. Someone Else"), "UNSURE", "not in your provider list");
		JsonNode nobody = check(desk, p, null);
		is(nobody, "UNSURE", "No provider chosen yet");
		assertThat(nobody.get("approved")).hasSize(1);
		assertThat(check(desk, p, "Dr. Sam Smith", Map.of("appointmentType", "CALLBACK")).get("level").asText()).isEqualTo("NONE");
		assertThat(check(desk, patient(null, null), "Dr. Sam Smith").get("level").asText()).isEqualTo("NONE");
		assertThat(check(desk, patient("Self-pay", null), "Dr. Sam Smith").get("level").asText()).isEqualTo("NONE");
	}

	@Test
	void aWrongPlanIsNeverGreen() throws Exception {
		enroll(smith, "Aetna", "Approved", "effectiveOn", "2020-01-01", "recredDue", "2099-01-01");
		is(check(desk, patient("Aetna", null), "Dr. Sam Smith"), "GREEN", "approved with Aetna");
		is(check(desk, patient("Aetna", "Medicare Advantage HMO"), "Dr. Sam Smith"), "YELLOW", "another kind of plan");
		is(check(desk, patient("Aetna Medicare Advantage", null), "Dr. Sam Smith"), "UNSURE", "does not know which of your payers");
		// Approved for PPO only, denied for HMO
		enroll(lee, "Aetna", "Approved", "effectiveOn", "2020-01-01", "recredDue", "2099-01-01", "products", "PPO");
		is(check(desk, patient("Aetna", null), "Dr. Ann Lee"), "GREEN", "This is for PPO, so check the patient’s plan");
		enroll(lee, "Aetna", "Denied", "products", "HMO");
		is(check(desk, patient("Aetna", "Open Access HMO"), "Dr. Ann Lee"), "RED", "not in network");
		is(check(desk, patient("Aetna", "PPO 500"), "Dr. Ann Lee"), "GREEN", "approved with Aetna");
		is(check(desk, patient("Aetna", null), "Dr. Ann Lee"), "YELLOW", "only for PPO");
	}

	@Test
	void theOfficeDecidesTheState() throws Exception {
		call(owner, post(OPS + "locations"), Map.of("name", "Austin office", "vals", Map.of("street", "1 Main St", "city", "Austin", "state", "TX", "zip", "78701")), 201);
		call(owner, post(OPS + "locations"), Map.of("name", "Miami office", "vals", Map.of("street", "1 Main St", "city", "Miami", "state", "FL", "zip", "33101")), 201);
		String p = patient("Aetna", null);
		enroll(smith, "Aetna", "Approved", "effectiveOn", "2020-01-01", "recredDue", "2099-01-01", "state", "TX");
		is(check(desk, p, "Dr. Sam Smith", Map.of("location", "austin office")), "GREEN", "approved");
		is(check(desk, p, "Dr. Sam Smith", Map.of("location", "Miami office")), "YELLOW", "application is for TX, and this office is in FL");
		enroll(lee, "Aetna", "Approved", "effectiveOn", "2020-01-01", "recredDue", "2099-01-01");
		is(check(desk, p, "Dr. Ann Lee", Map.of("location", "Miami office")), "GREEN", "The state is not recorded");
	}

	@Test
	void namesAreMatchedOnce() throws Exception {
		enroll(smith, "Aetna", "Approved", "effectiveOn", "2020-01-01", "recredDue", "2099-01-01");
		String atena = patient("atena", null);
		patient("ATENA ", null);
		String oscar = patient("Oscar Health", null);
		patient("aetna", null);
		patient("Other", null);
		is(check(owner, atena, "Dr. Sam Smith"), "UNSURE", "under Names to match");
		is(check(desk, atena, "Dr. Sam Smith"), "UNSURE", "Ask your credentialing person");

		JsonNode open = call(owner, get(OPS + "payer-names"), null, 200).get("open");
		assertThat(open).hasSize(2);
		assertThat(open.get(0).get("patients").asInt()).isEqualTo(2);
		assertThat(open.get(0).get("suggestedName").asText()).isEqualTo("Aetna");
		assertThat(open.get(1).get("suggestedName").isNull()).isTrue();

		call(desk, get(OPS + "payer-names"), null, 403);
		call(desk, put(OPS + "payer-names"), Map.of("name", "atena", "payerId", payer("Aetna")), 403);
		call(owner, put(OPS + "payer-names"), Map.of("name", "atena", "payerId", UUID.randomUUID()), 400);
		call(owner, put(OPS + "payer-names"), Map.of("name", "atena", "payerId", payer("Aetna")), 200);
		JsonNode left = call(owner, put(OPS + "payer-names"), Map.of("name", "Oscar Health"), 200);
		assertThat(left.get("open")).isEmpty();
		assertThat(left.get("decided")).hasSize(2);
		is(check(desk, atena, "Dr. Sam Smith"), "GREEN", "approved with Aetna");
		is(check(desk, oscar, "Dr. Sam Smith"), "YELLOW", "not on your payer list");
		assertThat(call(owner, put(OPS + "payer-names"), Map.of("name", "atena", "undo", true), 200).get("open")).hasSize(1);
		is(check(desk, atena, "Dr. Sam Smith"), "UNSURE", "Not sure");
	}

	@Test
	void bookingIsNeverStoppedAndRedIsRemembered() throws Exception {
		enroll(smith, "Aetna", "Denied");
		String p = patient("Aetna", null);
		String visit = book(desk, p, "Dr. Sam Smith", 14).get("id").asText();
		String log = "SELECT COUNT(*) FROM crm_activities WHERE patient_id = ? AND subject = 'Booked with a provider who is not in network'";
		assertThat(jdbc.queryForObject(log, Integer.class, UUID.fromString(p))).isEqualTo(1);
		assertThat(jdbc.queryForObject("SELECT body FROM crm_activities WHERE patient_id = ? AND subject LIKE 'Booked with a provider%'", String.class, UUID.fromString(p)))
				.isEqualTo("Sam Smith is not in network with Aetna.");

		// Renamed: the visit still knows its provider, and the same person cannot be booked twice under the new name
		assertThat(jdbc.queryForObject("SELECT provider_id FROM crm_appointments WHERE id = ?", UUID.class, UUID.fromString(visit))).isEqualTo(smith.getId());
		jdbc.update("UPDATE staff_members SET last_name = 'Jones' WHERE id = ?", smith.getId());
		is(check(desk, p, "Dr. Sam Smith", Map.of("appointmentId", visit)), "RED", "Sam Jones is not in network");
		is(check(desk, p, "Dr. Sam Smith"), "UNSURE", "not in your provider list");
		Instant start = jdbc.queryForObject("SELECT starts_at FROM crm_appointments WHERE id = ?", java.sql.Timestamp.class, UUID.fromString(visit)).toInstant();
		call(desk, post(VISITS), Map.of("patientId", patient("Aetna", null), "providerName", "Dr. Sam Jones", "startsAt", start.toString()), 409);
		// Edited without touching the provider: the link stays, and nothing new is written to the timeline
		call(desk, put(VISITS + "/" + visit), Map.of("patientId", p, "providerName", "Dr. Sam Smith", "startsAt", start.plusSeconds(3600).toString()), 200);
		assertThat(jdbc.queryForObject("SELECT provider_id FROM crm_appointments WHERE id = ?", UUID.class, UUID.fromString(visit))).isEqualTo(smith.getId());
		assertThat(jdbc.queryForObject(log, Integer.class, UUID.fromString(p))).isEqualTo(1);
	}

	private void modules(String... keys) {
		var o = organizations.findById(org).orElseThrow();
		o.setEnabledServices(new java.util.HashSet<>(java.util.Set.of(keys)));
		organizations.saveAndFlush(o);
		entitlements.evict(org);
	}

	private JsonNode list(Cookie who) throws Exception {
		return call(who, get(VISITS + "/billing-checks").param("from", Instant.now().minus(30, ChronoUnit.DAYS).toString())
				.param("to", Instant.now().plus(60, ChronoUnit.DAYS).toString()).param("tz", "UTC"), null, 200);
	}

	@Test
	void theListFollowsTheApproval() throws Exception {
		String aetna = patient("Aetna", null);
		String visit = book(desk, aetna, "Dr. Sam Smith", 14).get("id").asText();
		assertThat(list(owner).get("on").asBoolean()).as("no approvals recorded yet").isFalse();

		String id = enroll(smith, "Aetna", "In process");
		String self = book(desk, patient(null, null), "Dr. Sam Smith", 16).get("id").asText();
		String unknown = book(desk, patient("Oscar Health", null), "Dr. Ann Lee", 16).get("id").asText();
		String gone = book(desk, aetna, "Dr. Ann Lee", 18).get("id").asText();
		jdbc.update("UPDATE crm_appointments SET status = 'CANCELLED' WHERE id = ?", UUID.fromString(gone));
		String past = book(desk, aetna, "Dr. Ann Lee", 20).get("id").asText();
		jdbc.update("UPDATE crm_appointments SET starts_at = NOW() - INTERVAL '3 days' WHERE id = ?", UUID.fromString(past));
		JsonNode l = list(desk);
		assertThat(l.get("on").asBoolean()).isTrue();
		is(l.get("visits").get(visit), "YELLOW", "not approved yet");
		is(l.get("visits").get(unknown), "UNSURE", "does not know which of your payers");
		for (String none : new String[] { self, gone, past }) {
			assertThat(l.get("visits").has(none)).isFalse();
		}
		assertThat(l.toString()).doesNotContain("In process");
		jdbc.update("UPDATE ops_payer_enrollments SET status = 'Denied' WHERE id = ?", UUID.fromString(id));
		is(list(desk).get("visits").get(visit), "RED", "Sam Smith is not in network with Aetna.");
		jdbc.update("UPDATE ops_payer_enrollments SET status = 'Approved', effective_on = DATE '2020-01-01' WHERE id = ?", UUID.fromString(id));
		is(list(desk).get("visits").get(visit), "GREEN", "approved with Aetna");
		// The same answer as while booking
		assertThat(check(desk, aetna, "Dr. Sam Smith").get("level").asText()).isEqualTo("GREEN");
	}

	@Test
	void itFollowsTheModulesOfThePractice() throws Exception {
		String p = patient("atena", null);
		String aetna = patient("Aetna", null);
		is(check(owner, aetna, "Dr. Sam Smith"), "SETUP", "Record your payer approvals");
		// Patient Access only, although the trial would allow Operations: nothing about approvals, also no hint
		modules("crm");
		assertThat(check(owner, aetna, "Dr. Sam Smith").get("level").asText()).isEqualTo("NONE");
		modules("crm", "ops");
		enroll(smith, "Aetna", "Denied");
		is(check(desk, aetna, "Dr. Sam Smith"), "RED", "not in network");
		assertThat(call(owner, get(OPS + "payer-names"), null, 200).get("open")).hasSize(1);

		// Operations turned off later: old approvals say nothing, and booking works as before
		modules("crm");
		assertThat(check(owner, aetna, "Dr. Sam Smith").get("level").asText()).isEqualTo("NONE");
		assertThat(list(owner).get("on").asBoolean()).isFalse();
		assertThat(call(desk, get(VISITS + "/payers"), null, 200)).isEmpty();
		book(desk, aetna, "Dr. Sam Smith", 14);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_activities WHERE patient_id = ? AND subject LIKE 'Booked with a provider%'", Integer.class,
				UUID.fromString(aetna))).isZero();

		// Operations only: credentialing works, and there are no patient names to match
		modules("ops");
		assertThat(call(owner, get(OPS + "enrollments"), null, 200)).hasSize(1);
		assertThat(call(owner, get(OPS + "payer-names"), null, 200).get("open")).isEmpty();
		modules("crm", "ops");
		is(check(desk, aetna, "Dr. Sam Smith"), "RED", "not in network");
	}

	private JsonNode waiting() throws Exception {
		return call(owner, get(OPS + "enrollments/waiting").param("tz", "UTC"), null, 200);
	}

	private JsonNode home(Cookie who) throws Exception {
		return call(who, get("/api/v1/dashboard/summary").param("tz", "UTC"), null, 200);
	}

	@Test
	void applicationsKnowTheirWaitingVisits() throws Exception {
		String aetna = patient("Aetna", null);
		book(desk, aetna, "Dr. Sam Smith", 14);
		assertThat(waiting().get("on").asBoolean()).as("nothing recorded").isFalse();
		assertThat(home(owner).get("visitsWaitingApproval").isNull()).isTrue();

		String smiths = enroll(smith, "Aetna", "In process");
		String lees = enroll(lee, "Aetna", "Additional info requested");
		String cigna = enroll(lee, "Cigna", "Not started");
		book(desk, aetna, "Dr. Sam Smith", 16);
		String sooner = book(desk, aetna, "Dr. Ann Lee", 18).get("id").asText();
		jdbc.update("UPDATE crm_appointments SET starts_at = starts_at - INTERVAL '3 days' WHERE id = ?", UUID.fromString(sooner));
		String gone = book(desk, aetna, "Dr. Ann Lee", 20).get("id").asText();
		jdbc.update("UPDATE crm_appointments SET status = 'CANCELLED' WHERE id = ?", UUID.fromString(gone));
		book(desk, patient(null, null), "Dr. Ann Lee", 12);

		JsonNode w = waiting();
		assertThat(w.get("visits").asInt()).isEqualTo(3);
		assertThat(w.get("start").asText()).isEqualTo("Sam Smith (Aetna)");
		assertThat(w.get("applications").get(smiths).get("visits").asInt()).isEqualTo(2);
		assertThat(w.get("applications").get(lees).get("visits").asInt()).isEqualTo(1);
		assertThat(w.get("applications").get(lees).get("first").asText()).isEqualTo(LocalDate.now(java.time.ZoneOffset.UTC).plusDays(7).toString());
		assertThat(w.get("applications").has(cigna)).isFalse();
		// The same visits as in the appointment list
		int yellow = 0;
		for (JsonNode v : list(owner).get("visits")) {
			yellow += "YELLOW".equals(v.get("level").asText()) ? 1 : 0;
		}
		assertThat(yellow).isEqualTo(3);
		JsonNode home = home(owner);
		assertThat(home.get("visitsWaitingApproval").asInt()).isEqualTo(3);
		assertThat(home.get("attention").toString()).contains("3 booked visits wait for a payer approval", "Start with Sam Smith (Aetna)");
		call(desk, get(OPS + "enrollments/waiting"), null, 403);
		assertThat(home(desk).get("visitsWaitingApproval").isNull()).isTrue();

		// Approved for one plan, still open for another: the visit may need the open one, and counts once
		jdbc.update("UPDATE ops_payer_enrollments SET status = 'Approved', effective_on = DATE '2020-01-01', products = 'PPO' WHERE id = ?", UUID.fromString(smiths));
		assertThat(waiting().get("applications").has(smiths)).isFalse();
		String hmo = enroll(smith, "Aetna", "In process", "products", "HMO");
		assertThat(waiting().get("applications").get(hmo).get("visits").asInt()).isEqualTo(2);
		// Denied: nothing waits for it any more
		jdbc.update("UPDATE ops_payer_enrollments SET status = 'Denied' WHERE id = ?", UUID.fromString(lees));
		assertThat(waiting().get("visits").asInt()).isEqualTo(2);

		modules("ops");
		assertThat(waiting().get("on").asBoolean()).isFalse();
		assertThat(home(owner).get("visitsWaitingApproval").isNull()).isTrue();
		modules("crm");
		assertThat(home(owner).get("visitsWaitingApproval").isNull()).isTrue();
	}

	@Test
	void twoProvidersWithOneNameAndOtherPractices() throws Exception {
		enroll(smith, "Aetna", "Approved", "effectiveOn", "2020-01-01", "recredDue", "2099-01-01");
		provider(org, "Sam", "Smith");
		String p = patient("Aetna", null);
		is(check(desk, p, "Dr. Sam Smith"), "UNSURE", "Two of your providers are named Sam Smith");

		UUID other = practice(1).getId();
		Cookie stranger = memberSession(other, "OWNER");
		call(stranger, post(VISITS + "/billing-check"), Map.of("patientId", p, "providerName", "Dr. Sam Smith"), 404);
		call(stranger, get(OPS + "payers"), null, 200);
		JsonNode theirs = call(stranger, post(VISITS + "/billing-check"), Map.of("insurancePayer", "Aetna", "providerName", "Dr. Ann Lee"), 200);
		assertThat(theirs.get("level").asText()).isEqualTo("SETUP");
		assertThat(call(desk, get(VISITS + "/payers"), null, 200).toString()).contains("Aetna");
	}
}
