package com.crm.crm_backend.timeclock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.DayOfWeek;
import java.time.Instant;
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
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.domain.OrgRole;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.shared.security.JwtService;
import com.crm.crm_backend.shared.security.SessionCookieService;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.AutoRunResult;
import com.crm.crm_backend.timeclock.application.PayrollJobs;
import com.crm.crm_backend.timeclock.domain.TimeEntry;
import com.crm.crm_backend.timeclock.infrastructure.TimeEntryRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

/**
 * Phase 3, payroll that runs itself: double time and its pay, provider exports, timesheets sent in and
 * approved automatically after the period, fix requests (automatic when they match the schedule),
 * closing and reopening a pay period, overtime warnings and the Monday summary.
 */
@AutoConfigureMockMvc
class PayrollAutomationIntegrationTest extends BillingIntegrationTestBase {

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
	TimeEntryRepository entryRepo;
	@Autowired
	PayrollJobs jobs;

	UUID org;
	Person owner;
	Person fran;
	Person pat;
	LocalDate lastMon;   // last week's Monday = last (weekly) pay period
	LocalDate thisMon;

	record Person(UUID id, Cookie session, String name) {
	}

	@BeforeEach
	void setUp() throws Exception {
		org = practice(1).getId();
		owner = person("OWNER", "Olivia Owner");
		fran = person("FRONT", "Fran Fulltime");
		pat = person("FRONT", "Pat Parttime");
		LocalDate today = LocalDate.now(ZoneOffset.UTC);
		thisMon = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
		lastMon = thisMon.minusDays(7);
		send(owner, put("/api/v1/timeclock/settings"), """
				{"timezone":"UTC","payPeriod":"WEEKLY","periodAnchor":"%s","weekStart":"MONDAY","weeklyOtHours":40,"dailyOtHours":8,
				 "roundingMinutes":0,"allowManualEntries":true,"emailAlerts":false}
				""".formatted(lastMon)).andExpect(status().isOk());
		send(owner, put("/api/v1/timeclock/payroll/rules"), """
				{"autoSubmitTimesheets":true,"autoApproveTimesheets":true,"timesheetGraceHours":0,"autoApplyFixes":true,
				 "dailyDtHours":12,"dtMultiplier":2,"otWarningHours":4,"weeklySummary":true,"autoClosePeriods":true,"payrollFormat":"GENERIC"}
				""").andExpect(status().isOk()).andExpect(jsonPath("$.dailyDtHours").value(12));
	}

	/** 13 hours in a day: 8 regular, 4 overtime, 1 double time, each paid at its own rate; exports per provider. */
	@Test
	void doubleTimeIsCountedAndPaid() throws Exception {
		send(owner, post("/api/v1/timeclock/pay-rates"), """
				{"userId":"%s","effectiveFrom":"%s","hourlyRate":20}""".formatted(fran.id(), lastMon.minusDays(30)))
				.andExpect(status().isOk());
		entry(fran, lastMon.plusDays(1), 7, 20);
		send(owner, put("/api/v1/timeclock/payroll/ids/" + fran.id()), """
				{"payrollId":"F-100"}""").andExpect(status().isNoContent());

		JsonNode pay = body(send(owner, get("/api/v1/timeclock/payroll").param("from", lastMon.toString()), null)
				.andExpect(status().isOk()).andReturn());
		JsonNode row = row(pay, fran);
		assertThat(row.get("regularMinutes").asLong()).isEqualTo(480);
		assertThat(row.get("overtimeMinutes").asLong()).isEqualTo(240);
		assertThat(row.get("doubleTimeMinutes").asLong()).isEqualTo(60);
		assertThat(row.get("doubleTimePay").decimalValue()).isEqualByComparingTo("40.00");
		assertThat(row.get("grossPay").decimalValue()).isEqualByComparingTo("320.00"); // 160 + 120 + 40
		assertThat(row.get("payrollId").asText()).isEqualTo("F-100");

		String adp = send(owner, get("/api/v1/timeclock/payroll.csv").param("from", lastMon.toString()).param("format", "ADP"), null)
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(adp).startsWith("Co Code,Batch ID,File #").contains("\"F-100\",\"Fran Fulltime\",8.00,4.00,DBL,1.00");
		String paychex = send(owner, get("/api/v1/timeclock/payroll.csv").param("from", lastMon.toString()).param("format", "PAYCHEX"),
				null).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(paychex).contains("\"F-100\",\"Fulltime\",\"Fran\",8.00,4.00,1.00,0.00");

		// double time must start after daily overtime
		send(owner, put("/api/v1/timeclock/payroll/rules"), """
				{"dailyDtHours":6}""").andExpect(status().isBadRequest());
	}

	/** After the period: clean timesheets approved, the rest wait; a fix clears the last one and the period closes. */
	@Test
	void timesheetsApproveThemselvesAndThePeriodCloses() throws Exception {
		entry(fran, lastMon, 9, 17);
		String patEntry = entry(pat, lastMon.plusDays(1), 9, 21);
		TimeEntry e = entryRepo.findById(UUID.fromString(patEntry)).orElseThrow();
		e.setAutoClosed(true); // as if the system closed a forgotten shift
		entryRepo.saveAndFlush(e);

		AutoRunResult first = jobs.closeOut(org, Instant.now());
		assertThat(first.approved()).isEqualTo(1);
		assertThat(first.needLook()).isEqualTo(1);
		assertThat(first.closed()).isFalse();

		JsonNode team = team(lastMon);
		assertThat(teamRow(team, fran).get("status").asText()).isEqualTo("APPROVED");
		assertThat(teamRow(team, fran).get("autoDecided").asBoolean()).isTrue();
		assertThat(teamRow(team, pat).get("status").asText()).isEqualTo("SUBMITTED");
		assertThat(teamRow(team, pat).get("issues").get(0).asText()).isEqualTo("1 shift was clocked out automatically");

		// Pat asks for the real end time; nothing on the schedule, so a manager decides
		JsonNode fix = body(send(pat, post("/api/v1/timeclock/fixes"), """
				{"entryId":"%s","clockIn":"%sT09:00:00Z","clockOut":"%sT17:00:00Z","breakMinutes":30,"reason":"Forgot to clock out"}
				""".formatted(patEntry, lastMon.plusDays(1), lastMon.plusDays(1))).andExpect(status().isCreated()).andReturn());
		assertThat(fix.get("status").asText()).isEqualTo("PENDING");
		assertThat(team(lastMon).get("fixes")).hasSize(1);
		// closing now is refused: a timesheet isn't approved and a fix is waiting
		send(owner, post("/api/v1/timeclock/payroll/close"), """
				{"periodStart":"%s"}""".formatted(lastMon)).andExpect(status().isConflict());

		send(owner, post("/api/v1/timeclock/fixes/" + fix.get("id").asText() + "/approve"), "{}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
		TimeEntry fixed = entryRepo.findById(UUID.fromString(patEntry)).orElseThrow();
		assertThat(fixed.isAutoClosed()).isFalse();
		assertThat(fixed.getBreakMinutes()).isEqualTo(30);

		AutoRunResult second = jobs.closeOut(org, Instant.now());
		assertThat(second.approved()).isEqualTo(1);
		assertThat(second.closed()).isTrue();
		JsonNode closed = team(lastMon).get("closed");
		assertThat(closed.get("autoClosed").asBoolean()).isTrue();
		assertThat(closed.get("people").asInt()).isEqualTo(2);

		// a closed period is locked until a manager reopens it
		send(owner, post("/api/v1/timeclock/entries"), entryBody(pat, lastMon.plusDays(2), 9, 10))
				.andExpect(status().isConflict());
		send(owner, post("/api/v1/timeclock/timesheet/reject"), """
				{"userId":"%s","periodStart":"%s","note":"redo"}""".formatted(pat.id(), lastMon)).andExpect(status().isConflict());
		send(owner, post("/api/v1/timeclock/payroll/reopen"), """
				{"periodStart":"%s"}""".formatted(lastMon)).andExpect(status().isNoContent());
		send(owner, post("/api/v1/timeclock/timesheet/reject"), """
				{"userId":"%s","periodStart":"%s","note":"redo"}""".formatted(pat.id(), lastMon)).andExpect(status().isOk());
	}

	/** A missing shift that matches the schedule is added right away; anything else waits. */
	@Test
	void fixesThatMatchTheScheduleApplyThemselves() throws Exception {
		LocalDate day = lastMon.plusDays(2);
		send(owner, post("/api/v1/timeclock/schedule"), """
				{"userId":"%s","startsAt":"%sT09:00:00Z","endsAt":"%sT17:00:00Z"}""".formatted(fran.id(), day, day))
				.andExpect(status().isCreated());

		JsonNode auto = body(send(fran, post("/api/v1/timeclock/fixes"), """
				{"clockIn":"%sT09:05:00Z","clockOut":"%sT17:10:00Z","breakMinutes":30,"reason":"Phone was dead"}
				""".formatted(day, day)).andExpect(status().isCreated()).andReturn());
		assertThat(auto.get("status").asText()).isEqualTo("APPROVED");
		assertThat(auto.get("decidedByName").asText()).isEqualTo("Automatic");

		JsonNode sheet = body(send(fran, get("/api/v1/timeclock/timesheet").param("periodStart", lastMon.toString()), null)
				.andExpect(status().isOk()).andReturn());
		assertThat(sheet.get("totals").get("workedMinutes").asLong()).isEqualTo(455);
		assertThat(sheet.get("fixes")).hasSize(1);
		assertThat(sheet.get("issues")).isEmpty(); // an applied fix isn't "changed by hand"

		JsonNode waits = body(send(fran, post("/api/v1/timeclock/fixes"), """
				{"clockIn":"%sT09:00:00Z","clockOut":"%sT11:00:00Z","reason":"Came in on Saturday"}
				""".formatted(lastMon.plusDays(5), lastMon.plusDays(5))).andExpect(status().isCreated()).andReturn());
		assertThat(waits.get("status").asText()).isEqualTo("PENDING");
		send(fran, post("/api/v1/timeclock/fixes/" + waits.get("id").asText() + "/approve"), "{}").andExpect(status().isForbidden());
		send(owner, post("/api/v1/timeclock/fixes/" + waits.get("id").asText() + "/deny"), "{}").andExpect(status().isBadRequest());
		send(owner, post("/api/v1/timeclock/fixes/" + waits.get("id").asText() + "/deny"), """
				{"note":"We were closed on Saturday"}""").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DENIED"));
	}

	/** Close to overtime, and scheduled into overtime, each alerted once. */
	@Test
	void overtimeWarnings() throws Exception {
		LocalDate mon = thisMon.plusDays(7); // next week, so the scheduled shifts are in the future
		for (int i = 0; i < 3; i++) {
			raw(fran, mon.plusDays(i), 6, 18);  // 36h
			raw(pat, mon.plusDays(i), 9, 17);   // 24h
		}
		for (int i = 3; i < 6; i++) {
			send(owner, post("/api/v1/timeclock/schedule"), """
					{"userId":"%s","startsAt":"%sT09:00:00Z","endsAt":"%sT15:00:00Z"}""".formatted(pat.id(), mon.plusDays(i), mon.plusDays(i)))
					.andExpect(status().isCreated()); // + 18h → 42h
		}
		Instant thursday = mon.plusDays(3).atTime(8, 0).toInstant(ZoneOffset.UTC);
		assertThat(jobs.overtimeWarnings(org, thursday)).isEqualTo(2);
		jobs.overtimeWarnings(org, thursday);

		List<String> mine = titles(owner);
		assertThat(mine).containsOnlyOnce("Fran Fulltime is close to overtime", "Pat Parttime is scheduled into overtime");
		assertThat(titles(fran)).containsOnlyOnce("You're close to overtime");
	}

	/** Monday morning: managers get last week's numbers once. */
	@Test
	void mondaySummary() throws Exception {
		entry(fran, lastMon, 9, 17);
		assertThat(jobs.weeklySummary(org, thisMon.atTime(6, 0).toInstant(ZoneOffset.UTC))).isFalse(); // too early
		assertThat(jobs.weeklySummary(org, thisMon.atTime(8, 0).toInstant(ZoneOffset.UTC))).isTrue();
		jobs.weeklySummary(org, thisMon.atTime(9, 0).toInstant(ZoneOffset.UTC));
		assertThat(titles(owner)).containsOnlyOnce("Last week at a glance");
		assertThat(titles(fran)).doesNotContain("Last week at a glance");
	}

	/* ── Helpers ────────────────────────────────────────────────────── */

	/** A shift added by the owner (counts as a manager's entry, not "changed by hand"). Returns its id. */
	private String entry(Person who, LocalDate day, int from, int to) throws Exception {
		return body(send(owner, post("/api/v1/timeclock/entries"), entryBody(who, day, from, to)).andExpect(status().isCreated()).andReturn())
				.get("id").asText();
	}

	private static String entryBody(Person who, LocalDate day, int from, int to) {
		return """
				{"userId":"%s","clockIn":"%sT%02d:00:00Z","clockOut":"%sT%02d:00:00Z","reason":"Paper timesheet"}"""
				.formatted(who.id(), day, from, day, to);
	}

	/** A shift written straight to the database (any date, no checks). */
	private void raw(Person who, LocalDate day, int from, int to) {
		TimeEntry e = new TimeEntry();
		e.setOrganizationId(org);
		e.setUserId(who.id());
		e.setClockIn(day.atTime(from, 0).toInstant(ZoneOffset.UTC));
		e.setClockOut(day.atTime(to, 0).toInstant(ZoneOffset.UTC));
		entryRepo.saveAndFlush(e);
	}

	private JsonNode team(LocalDate period) throws Exception {
		return body(send(owner, get("/api/v1/timeclock/team/timesheets").param("periodStart", period.toString()), null)
				.andExpect(status().isOk()).andReturn());
	}

	private static JsonNode teamRow(JsonNode team, Person who) {
		for (JsonNode r : team.get("rows")) {
			if (r.get("userId").asText().equals(who.id().toString())) {
				return r;
			}
		}
		throw new AssertionError("No row for " + who.name());
	}

	private static JsonNode row(JsonNode payroll, Person who) {
		return teamRow(payroll, who);
	}

	private List<String> titles(Person who) throws Exception {
		JsonNode a = body(send(who, get("/api/v1/timeclock/alerts"), null).andExpect(status().isOk()).andReturn());
		List<String> out = new ArrayList<>();
		a.get("items").forEach(i -> out.add(i.get("title").asText()));
		return out;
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
