package com.crm.crm_backend.timeclock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.domain.OrgRole;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.shared.security.JwtService;
import com.crm.crm_backend.shared.security.SessionCookieService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

/**
 * Phase 2, a schedule that builds itself: repeating patterns (skipping holidays), drafts and publishing,
 * availability and the shift checks (overtime, role, license), open shifts picked up with automatic approval,
 * give-aways, approved time off turning a shift into an open shift, and auto-fill.
 */
@AutoConfigureMockMvc
class ScheduleAutomationIntegrationTest extends BillingIntegrationTestBase {

	@Autowired
	MockMvc mvc;
	@Autowired
	JwtService jwt;
	@Autowired
	ObjectMapper json;
	@Autowired
	UserRepository users;
	@Autowired
	MembershipRepository memberships;
	@Autowired
	StaffMemberRepository staffRepo;

	UUID org;
	Person owner;
	Person full;
	Person part;
	LocalDate today;
	LocalDate monday; // next week's Monday
	LocalDate sunday;

	record Person(UUID id, Cookie session, String name) {
	}

	@BeforeEach
	void setUp() throws Exception {
		org = practice(1).getId();
		owner = person("OWNER", "Olivia Owner");
		full = person("FRONT", "Fran Fulltime");
		part = person("FRONT", "Pat Parttime");
		today = LocalDate.now(ZoneOffset.UTC);
		monday = today.with(TemporalAdjusters.next(DayOfWeek.MONDAY));
		sunday = monday.plusDays(6);
		send(owner, put("/api/v1/timeclock/settings"), """
				{"timezone":"UTC","payPeriod":"WEEKLY","weekStart":"MONDAY","weeklyOtHours":40,"dailyOtHours":0,"roundingMinutes":0,
				 "allowManualEntries":true,"emailAlerts":false}
				""").andExpect(status().isOk());
	}

	/** Mon–Fri 9–5 for Fran from next Monday: shifts appear right away, the holiday is skipped, edits stick. */
	@Test
	void patternsFillTheScheduleAndSkipHolidays() throws Exception {
		send(owner, post("/api/v1/timeclock/time-off/holidays"), """
				{"name":"Team day","date":"%s","recurring":false}""".formatted(monday.plusDays(2))).andExpect(status().isCreated());

		JsonNode pattern = body(send(owner, post("/api/v1/timeclock/schedule/patterns"), pattern(full, "09:00", "17:00"))
				.andExpect(status().isCreated()).andReturn());
		String patternId = pattern.get("id").asText();

		List<JsonNode> mine = shifts(full, monday, sunday);
		assertThat(mine).extracting(s -> s.get("date").asText())
				.containsExactly(monday.toString(), monday.plusDays(1).toString(), monday.plusDays(3).toString(), monday.plusDays(4).toString());
		assertThat(mine.get(0).get("startsAt").asText()).isEqualTo(monday + "T09:00:00Z");
		assertThat(mine.get(0).get("status").asText()).isEqualTo("PUBLISHED");

		// A manager moves Monday by hand; changing the pattern rebuilds the others but keeps Monday.
		String mondayId = mine.get(0).get("id").asText();
		send(owner, put("/api/v1/timeclock/schedule/" + mondayId), """
				{"startsAt":"%sT10:00:00Z","endsAt":"%sT18:00:00Z"}""".formatted(monday, monday)).andExpect(status().isOk());
		send(owner, put("/api/v1/timeclock/schedule/patterns/" + patternId), pattern(full, "08:00", "16:00")).andExpect(status().isOk());
		mine = shifts(full, monday, sunday);
		assertThat(mine).extracting(s -> s.get("startsAt").asText())
				.containsExactly(monday + "T10:00:00Z", monday.plusDays(1) + "T08:00:00Z", monday.plusDays(3) + "T08:00:00Z",
						monday.plusDays(4) + "T08:00:00Z");

		// Deleting the pattern removes its upcoming shifts, except the one changed by hand.
		// (The pattern also filled the week after: two weeks ahead by default.)
		assertThat(shifts(full, monday.plusWeeks(1), sunday.plusWeeks(1))).isNotEmpty();
		send(owner, delete("/api/v1/timeclock/schedule/patterns/" + patternId), null).andExpect(status().isOk());
		assertThat(shifts(full, monday, sunday)).hasSize(1);
		assertThat(shifts(full, monday.plusWeeks(1), sunday.plusWeeks(1))).isEmpty();
	}

	/** Drafts stay with managers until the week is published; then the person sees them and gets one alert. */
	@Test
	void draftsArePublishedInOneGo() throws Exception {
		send(owner, post("/api/v1/timeclock/schedule"), """
				{"userId":"%s","startsAt":"%sT09:00:00Z","endsAt":"%sT13:00:00Z","draft":true}""".formatted(part.id(), monday, monday))
				.andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("DRAFT"));

		assertThat(shifts(part, monday, sunday)).isEmpty();
		JsonNode managerView = schedule(owner, monday, sunday);
		assertThat(managerView.get("drafts").asInt()).isEqualTo(1);

		send(owner, post("/api/v1/timeclock/schedule/publish"), """
				{"from":"%s","to":"%s"}""".formatted(monday, sunday))
				.andExpect(status().isOk()).andExpect(jsonPath("$.published").value(1)).andExpect(jsonPath("$.people").value(1));
		assertThat(shifts(part, monday, sunday)).hasSize(1);
		JsonNode alerts = body(send(part, get("/api/v1/timeclock/alerts"), null).andExpect(status().isOk()).andReturn());
		assertThat(alerts.toString()).contains("Your schedule is out");
	}

	/** Availability, overtime and an expired license show up as problems on the manager's schedule. */
	@Test
	void shiftChecksShowProblems() throws Exception {
		send(part, post("/api/v1/timeclock/schedule/availability"), """
				{"weekday":2,"note":"School run"}""").andExpect(status().isCreated());
		send(owner, post("/api/v1/timeclock/schedule"), shift(part, monday.plusDays(1), 9, 13)).andExpect(status().isCreated());

		send(owner, post("/api/v1/timeclock/schedule/patterns"), pattern(full, "08:00", "16:00")).andExpect(status().isCreated());
		send(owner, post("/api/v1/timeclock/schedule"), shift(full, monday.plusDays(5), 9, 13)).andExpect(status().isCreated());

		StaffMember st = staffRecord(full);
		st.setLicenseExpiresOn(today.minusDays(3));
		staffRepo.saveAndFlush(st);

		JsonNode view = schedule(owner, monday, sunday);
		String all = view.get("shifts").toString();
		assertThat(all).contains("Not available on Tuesdays");
		assertThat(all).contains("Would be 44h this week (overtime after 40h)");
		assertThat(all).contains("License expired");
		assertThat(view.get("weekMinutes").get(full.id().toString()).asLong()).isEqualTo(44 * 60);
		assertThat(view.get("availability").toString()).contains("School run");
		assertThat(view.get("coverage")).hasSize(7);
	}

	/**
	 * Pat picks up an open shift that passes every check: approved on the spot. Fran (already at 40h) asks for another:
	 * it waits for a manager with the reason, and the manager approves it.
	 */
	@Test
	void openShiftsArePickedUp() throws Exception {
		String sat = open(monday.plusDays(5), 9, 13, "[]");
		send(part, post("/api/v1/timeclock/schedule/open/" + sat + "/pick-up"), null)
				.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"))
				.andExpect(jsonPath("$.decidedByName").value("Automatic"));
		assertThat(shifts(part, monday, sunday)).hasSize(1);
		send(full, post("/api/v1/timeclock/schedule/open/" + sat + "/pick-up"), null).andExpect(status().isConflict());

		send(owner, post("/api/v1/timeclock/schedule/patterns"), pattern(full, "08:00", "16:00")).andExpect(status().isCreated());
		String sun = open(sunday, 9, 13, "[]");
		JsonNode t = body(send(full, post("/api/v1/timeclock/schedule/open/" + sun + "/pick-up"), null)
				.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PENDING")).andReturn());
		assertThat(t.get("problems").toString()).contains("overtime");
		JsonNode managerAlerts = body(send(owner, get("/api/v1/timeclock/alerts"), null).andReturn());
		assertThat(managerAlerts.toString()).contains("Fran Fulltime wants to pick up an open shift");

		send(owner, post("/api/v1/timeclock/schedule/trades/" + t.get("id").asText() + "/approve"), "{}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
		assertThat(shifts(full, monday, sunday)).hasSize(6);
	}

	/** Fran offers Monday to anyone; Pat takes it and it moves to Pat automatically. */
	@Test
	void giveAwayIsTakenByAColleague() throws Exception {
		JsonNode created = body(send(owner, post("/api/v1/timeclock/schedule"), shift(full, monday, 9, 17)).andExpect(status().isCreated()).andReturn());
		String shiftId = created.get("id").asText();

		JsonNode offer = body(send(full, post("/api/v1/timeclock/schedule/" + shiftId + "/give-away"), "{\"note\":\"Dentist\"}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("OFFERED")).andReturn());
		send(full, post("/api/v1/timeclock/schedule/" + shiftId + "/give-away"), "{}").andExpect(status().isConflict());

		JsonNode partView = schedule(part, monday, sunday);
		assertThat(partView.get("trades").get(0).get("canTake").asBoolean()).isTrue();

		send(part, post("/api/v1/timeclock/schedule/trades/" + offer.get("id").asText() + "/take"), null)
				.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
		assertThat(shifts(part, monday, sunday)).hasSize(1);
		assertThat(shifts(full, monday, sunday)).isEmpty();
	}

	/** Approved time off turns the shift into an open shift and asks the people who can work it. */
	@Test
	void timeOffReleasesTheShift() throws Exception {
		send(owner, post("/api/v1/timeclock/schedule"), shift(full, monday.plusDays(3), 9, 17)).andExpect(status().isCreated());
		JsonNode r = body(send(full, post("/api/v1/timeclock/pto"), """
				{"type":"VACATION","startDate":"%s","endDate":"%s","hours":8}""".formatted(monday.plusDays(3), monday.plusDays(3)))
				.andExpect(status().isCreated()).andReturn());
		send(owner, post("/api/v1/timeclock/pto/" + r.get("id").asText() + "/approve"), "{}").andExpect(status().isOk());

		assertThat(shifts(full, monday, sunday)).isEmpty();
		JsonNode partView = schedule(part, monday, sunday);
		JsonNode openShift = partView.get("openShifts").get(0);
		assertThat(openShift.get("source").asText()).isEqualTo("TIME_OFF");
		assertThat(openShift.get("note").asText()).contains("Cover for Fran Fulltime");
		assertThat(openShift.get("myProblems")).isEmpty();
		JsonNode alerts = body(send(part, get("/api/v1/timeclock/alerts"), null).andReturn());
		assertThat(alerts.toString()).contains("Open shift:");
	}

	/** Auto-fill gives a front-desk open shift to the front-desk person with no problems and the fewest hours. */
	@Test
	void autoFillPicksTheBestPerson() throws Exception {
		send(owner, post("/api/v1/timeclock/schedule/patterns"), pattern(full, "08:00", "16:00")).andExpect(status().isCreated());
		String id = open(monday.plusDays(5), 9, 13, "[\"FRONT\"]");

		JsonNode candidates = body(send(owner, get("/api/v1/timeclock/schedule/open/" + id + "/candidates"), null)
				.andExpect(status().isOk()).andReturn());
		assertThat(candidates.get("candidates").get(0).get("name").asText()).isEqualTo("Pat Parttime");

		send(owner, post("/api/v1/timeclock/schedule/open/auto-fill"), """
				{"from":"%s","to":"%s"}""".formatted(monday, sunday))
				.andExpect(status().isOk()).andExpect(jsonPath("$.filled").value(1)).andExpect(jsonPath("$.left").value(0));
		assertThat(shifts(part, monday, sunday)).hasSize(1);
	}

	/** Schedule rules save and come back. */
	@Test
	void rulesAreSaved() throws Exception {
		send(owner, put("/api/v1/timeclock/schedule/rules"), """
				{"weeksAhead":4,"publishPatternShifts":false,"autoApproveTrades":false,"openShiftOnTimeOff":false,"minRestHours":10,
				 "appointmentsPerStaff":8}""").andExpect(status().isOk());
		send(owner, get("/api/v1/timeclock/schedule/rules"), null)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.weeksAhead").value(4))
				.andExpect(jsonPath("$.publishPatternShifts").value(false))
				.andExpect(jsonPath("$.minRestHours").value(10))
				.andExpect(jsonPath("$.appointmentsPerStaff").value(8));
		send(part, get("/api/v1/timeclock/schedule/rules"), null).andExpect(status().isForbidden());

		// With trades needing a manager, even a clean pick-up waits.
		String sat = open(monday.plusDays(5), 9, 13, "[]");
		send(part, post("/api/v1/timeclock/schedule/open/" + sat + "/pick-up"), null)
				.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PENDING"));
	}

	/* ── Helpers ────────────────────────────────────────────────────── */

	private String pattern(Person who, String start, String end) {
		return """
				{"userId":"%s","weekdays":[1,2,3,4,5],"startTime":"%s","endTime":"%s","everyWeeks":1,"startsOn":"%s"}
				""".formatted(who.id(), start, end, monday);
	}

	private static String shift(Person who, LocalDate day, int from, int to) {
		return """
				{"userId":"%s","startsAt":"%sT%02d:00:00Z","endsAt":"%sT%02d:00:00Z"}""".formatted(who.id(), day, from, day, to);
	}

	private String open(LocalDate day, int from, int to, String roles) throws Exception {
		JsonNode o = body(send(owner, post("/api/v1/timeclock/schedule/open"), """
				{"startsAt":"%sT%02d:00:00Z","endsAt":"%sT%02d:00:00Z","note":"Extra cover","roleKeys":%s}""".formatted(day, from, day, to, roles))
				.andExpect(status().isCreated()).andReturn());
		return o.get("id").asText();
	}

	private JsonNode schedule(Person who, LocalDate from, LocalDate to) throws Exception {
		return body(send(who, get("/api/v1/timeclock/schedule").param("from", from.toString()).param("to", to.toString()), null)
				.andExpect(status().isOk()).andReturn());
	}

	/** The person's own shifts as they see them (published only). */
	private List<JsonNode> shifts(Person who, LocalDate from, LocalDate to) throws Exception {
		List<JsonNode> out = new ArrayList<>();
		schedule(who, from, to).get("shifts").forEach(out::add);
		return out;
	}

	private StaffMember staffRecord(Person p) {
		StaffMember s = new StaffMember();
		s.setOrganizationId(org);
		s.setUserId(p.id());
		s.setFirstName(p.name().split(" ")[0]);
		s.setLastName(p.name().split(" ")[1]);
		s.setJobTitle("Front desk");
		s.setCategory("Staff");
		s.setEmploymentType("Full-time");
		s.setStartDate(today.minusYears(2));
		return staffRepo.saveAndFlush(s);
	}

	private Person person(String role, String name) {
		User u = new User();
		u.setEmail(role.toLowerCase() + "-" + UUID.randomUUID() + "@example.test");
		u.setPasswordHash("x");
		u.setFullName(name);
		u.setEmailVerified(true);
		u = users.saveAndFlush(u);
		Membership m = new Membership();
		m.setUserId(u.getId());
		m.setOrganizationId(org);
		m.setRole(OrgRole.valueOf(role));
		memberships.saveAndFlush(m);
		String token = jwt.generateToken(u.getId(), org, u.getEmail(), role, true, false);
		return new Person(u.getId(), new Cookie(SessionCookieService.COOKIE_NAME, token), name);
	}

	private ResultActions send(Person who, MockHttpServletRequestBuilder req, String body) throws Exception {
		req.cookie(who.session());
		if (body != null) {
			req.contentType(MediaType.APPLICATION_JSON).content(body);
		}
		return mvc.perform(req);
	}

	private JsonNode body(MvcResult r) throws Exception {
		return json.readTree(r.getResponse().getContentAsString());
	}
}
