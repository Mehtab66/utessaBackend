package com.crm.crm_backend.timeclock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.UUID;

import org.junit.jupiter.api.Assumptions;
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
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.domain.OrgRole;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.shared.security.JwtService;
import com.crm.crm_backend.shared.security.SessionCookieService;
import com.crm.crm_backend.timeclock.application.TimeClockJobs;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

/**
 * The Time Clock upgrade end to end: paid / unpaid breaks, the meal break question, automatic
 * clock-out, scheduled shifts (late, left early, no-show, early clock-in), pay rates and gross pay,
 * PTO / sick balances with accruals, and alerts.
 */
@AutoConfigureMockMvc
class TimeClockUpgradeIntegrationTest extends BillingIntegrationTestBase {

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
	TimeClockJobs jobs;

	UUID org;
	Person owner;
	Person manager;
	Person staff;
	LocalDate lastMonday;

	record Person(UUID id, Cookie session, String name) {
	}

	@BeforeEach
	void setUp() throws Exception {
		org = practice(1).getId();
		owner = person("OWNER", "Olivia Owner");
		manager = person("MANAGER", "Marco Manager");
		staff = person("FRONT", "Sam Staff");
		lastMonday = LocalDate.now(ZoneOffset.UTC).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(1);
		send(owner, put("/api/v1/timeclock/settings"), """
				{"timezone":"UTC","payPeriod":"WEEKLY","weekStart":"MONDAY","weeklyOtHours":40,"dailyOtHours":0,"roundingMinutes":0,
				 "allowManualEntries":true,"emailAlerts":false}
				""").andExpect(status().isOk());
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

	private String shift(LocalDate day, int fromHour, int toHour, int breaks, String reason) {
		return """
				{"clockIn":"%sT%02d:00:00Z","clockOut":"%sT%02d:00:00Z","breakMinutes":%d,"reason":"%s"}
				""".formatted(day, fromHour, day, toHour, breaks, reason);
	}

	private void work(Person who, LocalDate day, int from, int to) throws Exception {
		send(who, post("/api/v1/timeclock/entries"), shift(day, from, to, 0, "Paper timesheet")).andExpect(status().isCreated());
	}

	private JsonNode alerts(Person who) throws Exception {
		return body(send(who, get("/api/v1/timeclock/alerts"), null).andExpect(status().isOk()).andReturn());
	}

	private boolean hasAlert(Person who, String kind) throws Exception {
		for (JsonNode a : alerts(who).get("items")) {
			if (a.get("kind").asText().equals(kind)) {
				return true;
			}
		}
		return false;
	}

	/* ── Breaks ─────────────────────────────────────────────────────── */

	@Test
	void paidRestBreaksCountAsWorkedTime() throws Exception {
		send(staff, post("/api/v1/timeclock/entries"), """
				{"clockIn":"%sT09:00:00Z","clockOut":"%sT17:00:00Z","breakMinutes":30,"paidBreakMinutes":20,"reason":"Paper"}
				""".formatted(lastMonday, lastMonday))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.workedMinutes").value(450))
				.andExpect(jsonPath("$.paidBreakMinutes").value(20))
				.andExpect(jsonPath("$.breakMinutes").value(30));
		send(staff, get("/api/v1/timeclock/timesheet?periodStart=" + lastMonday), null)
				.andExpect(jsonPath("$.totals.paidBreakMinutes").value(20))
				.andExpect(jsonPath("$.totals.breakMinutes").value(30));
		// Breaks can't fill the whole shift
		send(staff, post("/api/v1/timeclock/entries"), """
				{"clockIn":"%sT09:00:00Z","clockOut":"%sT10:00:00Z","breakMinutes":40,"paidBreakMinutes":20,"reason":"Paper"}
				""".formatted(lastMonday.plusDays(1), lastMonday.plusDays(1))).andExpect(status().isBadRequest());
	}

	@Test
	void restAndMealBreaksFromTheClock() throws Exception {
		send(staff, post("/api/v1/timeclock/clock-in"), null).andExpect(status().isOk());
		send(staff, post("/api/v1/timeclock/break/start"), "{\"type\":\"NAP\"}").andExpect(status().isBadRequest());
		send(staff, post("/api/v1/timeclock/break/start"), "{\"type\":\"REST\"}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.state").value("BREAK")).andExpect(jsonPath("$.breakType").value("REST"));
		send(staff, post("/api/v1/timeclock/break/end"), null).andExpect(status().isOk());
		send(staff, post("/api/v1/timeclock/break/start"), "{\"type\":\"MEAL\"}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.breakType").value("MEAL"));
		send(staff, post("/api/v1/timeclock/clock-out"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.today[0].mealTaken").value(true));
	}

	@Test
	void longShiftAsksAboutTheMealBreakAtClockOut() throws Exception {
		MvcResult in = send(staff, post("/api/v1/timeclock/clock-in"), null).andExpect(status().isOk()).andReturn();
		String id = body(in).get("current").get("id").asText();
		Instant sevenHoursAgo = Instant.now().minus(7, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MINUTES);
		send(manager, put("/api/v1/timeclock/entries/" + id), "{\"clockIn\":\"" + sevenHoursAgo + "\",\"reason\":\"Started earlier\"}")
				.andExpect(status().isOk());
		send(staff, get("/api/v1/timeclock/status"), null).andExpect(jsonPath("$.mealCheckNeeded").value(true));
		send(staff, post("/api/v1/timeclock/clock-out"), null)
				.andExpect(status().isConflict()).andExpect(jsonPath("$.message").value(containsString("meal break")));
		send(staff, post("/api/v1/timeclock/clock-out"), "{\"mealBreak\":\"WAIVED\"}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.state").value("OUT"));
		assertThat(hasAlert(manager, "MEAL_WAIVED")).isTrue();
		send(manager, get("/api/v1/timeclock/team/timesheets"), null)
				.andExpect(jsonPath("$.rows[?(@.userId=='" + staff.id() + "')].flags.mealWaived").value(1));
	}

	@Test
	void mealBreakTakenAtClockOutIsTakenOff() throws Exception {
		MvcResult in = send(staff, post("/api/v1/timeclock/clock-in"), null).andExpect(status().isOk()).andReturn();
		String id = body(in).get("current").get("id").asText();
		Instant ago = Instant.now().minus(8, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MINUTES);
		send(manager, put("/api/v1/timeclock/entries/" + id), "{\"clockIn\":\"" + ago + "\",\"reason\":\"Started earlier\"}")
				.andExpect(status().isOk());
		MvcResult out = send(staff, post("/api/v1/timeclock/clock-out"), "{\"mealBreak\":\"TAKEN\"}").andExpect(status().isOk()).andReturn();
		JsonNode entry = null;
		for (JsonNode e : body(out).get("today")) {
			if (e.get("id").asText().equals(id)) {
				entry = e;
			}
		}
		assertThat(entry).isNotNull();
		assertThat(entry.get("breakMinutes").asLong()).isEqualTo(30);
		assertThat(entry.get("workedMinutes").asLong()).isBetween(449L, 451L);
	}

	/* ── Automatic clock-out ────────────────────────────────────────── */

	@Test
	void forgottenShiftsAreClosedAutomatically() throws Exception {
		MvcResult in = send(staff, post("/api/v1/timeclock/clock-in"), null).andExpect(status().isOk()).andReturn();
		String id = body(in).get("current").get("id").asText();
		Instant started = Instant.now().minus(13, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MINUTES);
		send(manager, put("/api/v1/timeclock/entries/" + id), "{\"clockIn\":\"" + started + "\",\"reason\":\"Test\"}")
				.andExpect(status().isOk());

		jobs.closeForgottenShifts(Instant.now());

		send(staff, get("/api/v1/timeclock/status"), null).andExpect(jsonPath("$.state").value("OUT"));
		JsonNode history = body(send(staff, get("/api/v1/timeclock/entries/" + id + "/history"), null).andReturn());
		assertThat(history.get(history.size() - 1).get("actorName").asText()).isEqualTo("Utessa (automatic)");
		assertThat(hasAlert(staff, "AUTO_CLOCK_OUT")).isTrue();
		assertThat(hasAlert(manager, "AUTO_CLOCK_OUT")).isTrue();
		assertThat(hasAlert(owner, "AUTO_CLOCK_OUT")).isTrue();

		// Turned off: nothing is closed.
		send(owner, put("/api/v1/timeclock/settings"), "{\"autoClockOutHours\":0}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.autoClockOutHours").doesNotExist());
		MvcResult in2 = send(staff, post("/api/v1/timeclock/clock-in"), null).andExpect(status().isOk()).andReturn();
		String id2 = body(in2).get("current").get("id").asText();
		send(manager, put("/api/v1/timeclock/entries/" + id2), "{\"clockIn\":\"" + Instant.now().minus(30, ChronoUnit.MINUTES)
				.truncatedTo(ChronoUnit.MINUTES) + "\",\"reason\":\"Test\"}").andExpect(status().isOk());
		jobs.closeForgottenShifts(Instant.now().plus(20, ChronoUnit.HOURS));
		send(staff, get("/api/v1/timeclock/status"), null).andExpect(jsonPath("$.state").value("IN"));
	}

	/* ── Pay ────────────────────────────────────────────────────────── */

	@Test
	void grossPayUsesTheRateInEffectEachDay() throws Exception {
		send(staff, post("/api/v1/timeclock/pay-rates"), "{\"userId\":\"" + staff.id() + "\",\"hourlyRate\":20}").andExpect(status().isForbidden());
		send(manager, post("/api/v1/timeclock/pay-rates"), "{\"userId\":\"" + staff.id() + "\",\"hourlyRate\":-1}").andExpect(status().isBadRequest());
		send(manager, post("/api/v1/timeclock/pay-rates"), """
				{"userId":"%s","hourlyRate":20,"effectiveFrom":"%s"}""".formatted(staff.id(), lastMonday.minusDays(30))).andExpect(status().isOk());
		send(manager, post("/api/v1/timeclock/pay-rates"), """
				{"userId":"%s","hourlyRate":30,"effectiveFrom":"%s"}""".formatted(staff.id(), lastMonday.plusDays(3))).andExpect(status().isOk());

		// 9 hours Mon-Fri = 45 h: 27 h at $20, then Thu 9 h + Fri 4 h regular at $30 and 5 h overtime at $45.
		for (int i = 0; i < 5; i++) {
			work(staff, lastMonday.plusDays(i), 8, 17);
		}
		MvcResult pto = send(staff, post("/api/v1/timeclock/pto"), """
				{"type":"VACATION","startDate":"%s","endDate":"%s","hours":4}""".formatted(lastMonday.plusDays(5), lastMonday.plusDays(5)))
				.andExpect(status().isCreated()).andReturn();
		send(manager, post("/api/v1/timeclock/pto/" + body(pto).get("id").asText() + "/approve"), null).andExpect(status().isOk());
		work(manager, lastMonday, 9, 12); // a manager without a pay rate

		String range = "?from=" + lastMonday + "&to=" + lastMonday.plusDays(6);
		MvcResult r = send(manager, get("/api/v1/timeclock/payroll" + range), null).andExpect(status().isOk()).andReturn();
		JsonNode v = body(r);
		JsonNode sam = null;
		JsonNode marco = null;
		for (JsonNode row : v.get("rows")) {
			if (row.get("userId").asText().equals(staff.id().toString())) {
				sam = row;
			}
			if (row.get("userId").asText().equals(manager.id().toString())) {
				marco = row;
			}
		}
		assertThat(sam).isNotNull();
		assertThat(sam.get("hourlyRate").decimalValue()).isEqualByComparingTo("30");
		assertThat(sam.get("regularPay").decimalValue()).isEqualByComparingTo("930.00");   // 27x20 + 13x30
		assertThat(sam.get("overtimePay").decimalValue()).isEqualByComparingTo("225.00");  // 5 x 30 x 1.5
		assertThat(sam.get("ptoPay").decimalValue()).isEqualByComparingTo("120.00");       // 4 x 30
		assertThat(sam.get("grossPay").decimalValue()).isEqualByComparingTo("1275.00");
		assertThat(marco.get("missingRate").asBoolean()).isTrue();
		assertThat(marco.get("grossPay").isNull()).isTrue();
		assertThat(v.get("missingRates").asInt()).isEqualTo(1);
		assertThat(v.get("grossPay").decimalValue()).isEqualByComparingTo("1275.00");
		assertThat(v.get("unapproved").asInt()).isEqualTo(2);

		send(manager, get("/api/v1/timeclock/payroll.csv" + range), null)
				.andExpect(status().isOk())
				.andExpect(content().string(containsString("Gross pay")))
				.andExpect(content().string(containsString("930.00,225.00,120.00,0.00,0.00,1275.00")))
				.andExpect(content().string(containsString("\"No pay rate\"")));
	}

	@Test
	void overtimeExemptPeopleGetNoOvertime() throws Exception {
		send(manager, post("/api/v1/timeclock/pay-rates"), """
				{"userId":"%s","hourlyRate":50,"otExempt":true,"effectiveFrom":"%s"}""".formatted(staff.id(), lastMonday.minusDays(7)))
				.andExpect(status().isOk());
		for (int i = 0; i < 5; i++) {
			work(staff, lastMonday.plusDays(i), 8, 18);
		}
		send(staff, get("/api/v1/timeclock/timesheet?periodStart=" + lastMonday), null)
				.andExpect(jsonPath("$.totals.overtimeMinutes").value(0))
				.andExpect(jsonPath("$.totals.regularMinutes").value(50 * 60));
		send(manager, get("/api/v1/timeclock/payroll?from=" + lastMonday + "&to=" + lastMonday.plusDays(6)), null)
				.andExpect(jsonPath("$.rows[0].otExempt").value(true))
				.andExpect(jsonPath("$.rows[0].grossPay").value(2500.0));
		send(manager, get("/api/v1/timeclock/pay-rates"), null)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$[?(@.userId=='" + staff.id() + "')].current.hourlyRate").value(50.0));
	}

	/* ── Balances ───────────────────────────────────────────────────── */

	@Test
	void balancesLimitRequestsAndGrowWhenTimesheetsAreApproved() throws Exception {
		send(owner, put("/api/v1/timeclock/settings"), """
				{"trackBalances":true,"ptoAccrualPerHours":20,"ptoCapHours":0,"sickAccrualPerHours":30,"sickCapHours":40}
				""").andExpect(status().isOk()).andExpect(jsonPath("$.trackBalances").value(true));

		String vac = """
				{"type":"VACATION","startDate":"%s","endDate":"%s","hours":%d}""";
		LocalDate future = LocalDate.now(ZoneOffset.UTC).plusDays(20);
		send(staff, post("/api/v1/timeclock/pto"), vac.formatted(future, future, 8))
				.andExpect(status().isConflict()).andExpect(jsonPath("$.message").value(containsString("0 hours")));
		// Holiday and unpaid leave don't use a balance.
		send(staff, post("/api/v1/timeclock/pto"), """
				{"type":"UNPAID","startDate":"%s","endDate":"%s","hours":8}""".formatted(future.plusDays(10), future.plusDays(10)))
				.andExpect(status().isCreated());

		send(staff, post("/api/v1/timeclock/balances/adjust"), "{\"userId\":\"" + staff.id() + "\",\"bank\":\"PTO\",\"hours\":16,\"note\":\"x\"}")
				.andExpect(status().isForbidden());
		send(manager, post("/api/v1/timeclock/balances/adjust"), "{\"userId\":\"" + staff.id() + "\",\"bank\":\"PTO\",\"hours\":16}")
				.andExpect(status().isBadRequest());
		send(manager, post("/api/v1/timeclock/balances/adjust"),
				"{\"userId\":\"" + staff.id() + "\",\"bank\":\"PTO\",\"hours\":16,\"note\":\"Starting balance\"}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.banks[0].available").value(16.0));

		MvcResult first = send(staff, post("/api/v1/timeclock/pto"), vac.formatted(future, future, 8)).andExpect(status().isCreated()).andReturn();
		// 16 available, 8 pending: 10 more is too many.
		send(staff, post("/api/v1/timeclock/pto"), vac.formatted(future.plusDays(1), future.plusDays(1), 10)).andExpect(status().isConflict());
		send(manager, post("/api/v1/timeclock/pto/" + body(first).get("id").asText() + "/approve"), null)
				.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
		assertThat(hasAlert(manager, "PTO_REQUESTED")).isTrue();
		assertThat(hasAlert(staff, "PTO_APPROVED")).isTrue();
		send(staff, get("/api/v1/timeclock/balances"), null)
				.andExpect(jsonPath("$.tracked").value(true))
				.andExpect(jsonPath("$.banks[0].used").value(8.0))
				.andExpect(jsonPath("$.banks[0].available").value(8.0));

		// 40 hours approved: +2 PTO (1 per 20) and +1.33 sick (1 per 30).
		for (int i = 0; i < 5; i++) {
			work(staff, lastMonday.plusDays(i), 9, 17);
		}
		String decision = "{\"userId\":\"" + staff.id() + "\",\"periodStart\":\"" + lastMonday + "\"%s}";
		send(manager, post("/api/v1/timeclock/timesheet/approve"), decision.formatted("")).andExpect(status().isOk());
		send(staff, get("/api/v1/timeclock/balances"), null)
				.andExpect(jsonPath("$.banks[0].earned").value(18.0))
				.andExpect(jsonPath("$.banks[1].earned").value(1.33));
		// Approving again doesn't double it.
		send(manager, post("/api/v1/timeclock/timesheet/approve"), decision.formatted("")).andExpect(status().isOk());
		send(staff, get("/api/v1/timeclock/balances"), null).andExpect(jsonPath("$.banks[0].earned").value(18.0));
		// Sent back: the earned hours come off again.
		send(manager, post("/api/v1/timeclock/timesheet/reject"), decision.formatted(",\"note\":\"Fix Monday\"")).andExpect(status().isOk());
		send(staff, get("/api/v1/timeclock/balances"), null)
				.andExpect(jsonPath("$.banks[0].earned").value(16.0))
				.andExpect(jsonPath("$.banks[1].earned").value(0.0));
		assertThat(hasAlert(staff, "TIMESHEET_REJECTED")).isTrue();

		send(manager, get("/api/v1/timeclock/team/balances"), null)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$[?(@.userId=='" + staff.id() + "')].pto.available").value(8.0));
	}

	@Test
	void sickAccrualStopsAtTheCap() throws Exception {
		send(owner, put("/api/v1/timeclock/settings"), "{\"sickAccrualPerHours\":30,\"sickCapHours\":1}").andExpect(status().isOk());
		for (int i = 0; i < 5; i++) {
			work(staff, lastMonday.plusDays(i), 8, 18);
		}
		send(manager, post("/api/v1/timeclock/timesheet/approve"), "{\"userId\":\"" + staff.id() + "\",\"periodStart\":\"" + lastMonday + "\"}")
				.andExpect(status().isOk());
		send(staff, get("/api/v1/timeclock/balances"), null).andExpect(jsonPath("$.banks[1].earned").value(1.0));
	}

	/* ── Schedule ───────────────────────────────────────────────────── */

	private String planned(Person who, LocalDate day, String from, String to) {
		return """
				{"userId":"%s","startsAt":"%sT%s:00Z","endsAt":"%sT%s:00Z"}""".formatted(who.id(), day, from, day, to);
	}

	@Test
	void scheduleShowsLateLeftEarlyAndNoShows() throws Exception {
		send(staff, post("/api/v1/timeclock/schedule"), planned(staff, lastMonday, "09:00", "17:00")).andExpect(status().isForbidden());
		send(manager, post("/api/v1/timeclock/schedule"), planned(staff, lastMonday, "09:00", "17:00")).andExpect(status().isCreated());
		send(manager, post("/api/v1/timeclock/schedule"), planned(staff, lastMonday, "12:00", "14:00")).andExpect(status().isConflict());
		send(manager, post("/api/v1/timeclock/schedule"), planned(staff, lastMonday, "17:00", "09:00")).andExpect(status().isBadRequest());
		send(manager, post("/api/v1/timeclock/schedule"), planned(staff, lastMonday.plusDays(1), "09:00", "17:00")).andExpect(status().isCreated());
		send(manager, post("/api/v1/timeclock/schedule"), planned(manager, lastMonday.plusDays(1), "08:00", "12:00")).andExpect(status().isCreated());

		// Tuesday: in at 9:20 (late 20), out at 16:30 (left 30 early). Monday: no punch at all.
		send(staff, post("/api/v1/timeclock/entries"), """
				{"clockIn":"%sT09:20:00Z","clockOut":"%sT16:30:00Z","breakMinutes":0,"reason":"Paper"}
				""".formatted(lastMonday.plusDays(1), lastMonday.plusDays(1))).andExpect(status().isCreated());
		MvcResult ts = send(staff, get("/api/v1/timeclock/timesheet?periodStart=" + lastMonday), null).andExpect(status().isOk()).andReturn();
		JsonNode t = body(ts);
		assertThat(t.get("days").get(0).get("noShow").asBoolean()).isTrue();
		assertThat(t.get("days").get(0).get("scheduledMinutes").asLong()).isEqualTo(480);
		JsonNode tue = t.get("days").get(1).get("entries").get(0);
		assertThat(tue.get("lateMinutes").asLong()).isEqualTo(20);
		assertThat(tue.get("leftEarlyMinutes").asLong()).isEqualTo(30);
		assertThat(t.get("flags").get("noShow").asInt()).isEqualTo(1);
		assertThat(t.get("flags").get("late").asInt()).isEqualTo(1);
		assertThat(t.get("totals").get("scheduledMinutes").asLong()).isEqualTo(960);

		// Staff see only their own shifts; managers see everyone's.
		String week = "?from=" + lastMonday + "&to=" + lastMonday.plusDays(6);
		send(staff, get("/api/v1/timeclock/schedule" + week), null).andExpect(jsonPath("$.shifts", hasSize(2))).andExpect(jsonPath("$.canEdit").value(false));
		send(manager, get("/api/v1/timeclock/schedule" + week), null).andExpect(jsonPath("$.shifts", hasSize(3)));

		// Copy the week forward two weeks (into the future).
		LocalDate target = lastMonday.plusWeeks(2);
		send(manager, post("/api/v1/timeclock/schedule/copy-week"), "{\"fromWeekStart\":\"" + lastMonday + "\",\"toWeekStart\":\"" + target + "\"}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.copied").value(3));
		send(manager, post("/api/v1/timeclock/schedule/copy-week"), "{\"fromWeekStart\":\"" + lastMonday + "\",\"toWeekStart\":\"" + target + "\"}")
				.andExpect(jsonPath("$.copied").value(0));
		assertThat(hasAlert(staff, "SCHEDULE")).isFalse(); // copies don't spam; single changes do
		send(manager, post("/api/v1/timeclock/schedule"), planned(staff, LocalDate.now(ZoneOffset.UTC).plusDays(3), "09:00", "13:00"))
				.andExpect(status().isCreated());
		assertThat(hasAlert(staff, "SCHEDULE")).isTrue();
	}

	@Test
	void earlyClockInIsLimitedWhenTheShiftIsLaterToday() throws Exception {
		Instant now = Instant.now().truncatedTo(ChronoUnit.MINUTES);
		Instant start = now.plus(2, ChronoUnit.HOURS);
		Assumptions.assumeTrue(start.atZone(ZoneOffset.UTC).toLocalDate().equals(now.atZone(ZoneOffset.UTC).toLocalDate()),
				"needs a shift later the same UTC day");
		send(owner, put("/api/v1/timeclock/settings"), "{\"earlyClockInMinutes\":15}").andExpect(status().isOk());
		send(manager, post("/api/v1/timeclock/schedule"), "{\"userId\":\"" + staff.id() + "\",\"startsAt\":\"" + start + "\",\"endsAt\":\""
				+ start.plus(4, ChronoUnit.HOURS) + "\"}").andExpect(status().isCreated());
		send(staff, get("/api/v1/timeclock/status"), null).andExpect(jsonPath("$.earliestClockIn").exists())
				.andExpect(jsonPath("$.schedule", hasSize(1)));
		send(staff, post("/api/v1/timeclock/clock-in"), null)
				.andExpect(status().isConflict()).andExpect(jsonPath("$.message").value(containsString("You can clock in from")));
		// No limit: allowed.
		send(owner, put("/api/v1/timeclock/settings"), "{\"earlyClockInMinutes\":-1}").andExpect(status().isOk());
		send(staff, post("/api/v1/timeclock/clock-in"), null).andExpect(status().isOk());
	}

	@Test
	void managersAreAlertedWhenSomeoneIsNotIn() throws Exception {
		Instant start = Instant.now().minus(20, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MINUTES);
		send(manager, post("/api/v1/timeclock/schedule"), "{\"userId\":\"" + staff.id() + "\",\"startsAt\":\"" + start + "\",\"endsAt\":\""
				+ start.plus(4, ChronoUnit.HOURS) + "\"}").andExpect(status().isCreated());
		send(manager, get("/api/v1/timeclock/team/now"), null)
				.andExpect(jsonPath("$[?(@.userId=='" + staff.id() + "')].notIn").value(true));
		jobs.alertLate(Instant.now());
		jobs.alertLate(Instant.now());
		long lateForOwner = 0;
		for (JsonNode a : alerts(owner).get("items")) {
			if (a.get("kind").asText().equals("LATE")) {
				lateForOwner++;
			}
		}
		assertThat(lateForOwner).isEqualTo(1);
		assertThat(hasAlert(staff, "LATE")).isTrue();
		assertThat(hasAlert(manager, "LATE")).isTrue();
	}

	/* ── Alerts ─────────────────────────────────────────────────────── */

	@Test
	void submittingAndApprovingSendAlertsThatCanBeRead() throws Exception {
		work(staff, lastMonday, 9, 17);
		send(staff, post("/api/v1/timeclock/timesheet/submit"), "{\"periodStart\":\"" + lastMonday + "\"}").andExpect(status().isOk());
		send(staff, post("/api/v1/timeclock/timesheet/submit"), "{\"periodStart\":\"" + lastMonday + "\"}").andExpect(status().isConflict());
		JsonNode a = alerts(manager);
		assertThat(a.get("unread").asLong()).isEqualTo(1);
		assertThat(a.get("items").get(0).get("kind").asText()).isEqualTo("TIMESHEET_SUBMITTED");
		assertThat(a.get("items").get(0).get("title").asText()).contains("Sam Staff");
		assertThat(hasAlert(owner, "TIMESHEET_SUBMITTED")).isTrue();
		assertThat(hasAlert(staff, "TIMESHEET_SUBMITTED")).isFalse();

		send(manager, post("/api/v1/timeclock/timesheet/approve"), "{\"userId\":\"" + staff.id() + "\",\"periodStart\":\"" + lastMonday + "\"}")
				.andExpect(status().isOk());
		assertThat(hasAlert(staff, "TIMESHEET_APPROVED")).isTrue();

		send(manager, post("/api/v1/timeclock/alerts/read-all"), null).andExpect(status().isOk()).andExpect(jsonPath("$.unread").value(0));
		String staffAlert = alerts(staff).get("items").get(0).get("id").asText();
		send(manager, post("/api/v1/timeclock/alerts/" + staffAlert + "/read"), null).andExpect(status().isNotFound());
		send(staff, post("/api/v1/timeclock/alerts/" + staffAlert + "/read"), null).andExpect(status().isOk()).andExpect(jsonPath("$.unread").value(0));
	}

	@Test
	void newSettingsAreValidated() throws Exception {
		send(owner, put("/api/v1/timeclock/settings"), "{\"restBreakMinutes\":0}").andExpect(status().isBadRequest());
		send(owner, put("/api/v1/timeclock/settings"), "{\"otMultiplier\":5}").andExpect(status().isBadRequest());
		send(owner, put("/api/v1/timeclock/settings"), "{\"autoClockOutHours\":2}").andExpect(status().isBadRequest());
		send(owner, put("/api/v1/timeclock/settings"), "{\"restBreakMinutes\":15,\"restBreakPaid\":false,\"mealBreakMinutes\":45,\"otMultiplier\":2,\"lateGraceMinutes\":10}")
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.restBreakMinutes").value(15))
				.andExpect(jsonPath("$.restBreakPaid").value(false))
				.andExpect(jsonPath("$.mealBreakMinutes").value(45))
				.andExpect(jsonPath("$.otMultiplier").value(2.0))
				.andExpect(jsonPath("$.lateGraceMinutes").value(10));
	}
}
