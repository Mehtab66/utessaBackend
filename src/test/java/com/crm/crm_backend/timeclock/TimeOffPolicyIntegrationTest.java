package com.crm.crm_backend.timeclock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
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
import com.crm.crm_backend.timeclock.application.BalanceService;
import com.crm.crm_backend.timeclock.application.HolidayService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

/**
 * Phase 1, time off that runs itself: policies placed by employment type / role / by hand, earning rates by
 * policy and years of service, yearly grants (part of a year for new hires), waiting periods, year-end
 * carryover, company holidays (paid automatically, premium for working them, next year added),
 * blackout dates, notice, most people off per day, auto-approve and clearing scheduled shifts.
 */
@AutoConfigureMockMvc
class TimeOffPolicyIntegrationTest extends BillingIntegrationTestBase {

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
	@Autowired
	BalanceService balances;
	@Autowired
	HolidayService holidays;
	@Autowired
	JdbcTemplate jdbc;

	UUID org;
	Person owner;
	Person hr;
	Person full;
	Person part;
	LocalDate lastMonday;
	LocalDate today;

	record Person(UUID id, Cookie session, String name) {
	}

	@BeforeEach
	void setUp() throws Exception {
		org = practice(1).getId();
		owner = person("OWNER", "Olivia Owner");
		hr = person("HR", "Hana HR");
		full = person("FRONT", "Fran Fulltime");
		part = person("FRONT", "Pat Parttime");
		today = LocalDate.now(ZoneOffset.UTC);
		lastMonday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(1);
		send(owner, put("/api/v1/timeclock/settings"), """
				{"timezone":"UTC","payPeriod":"WEEKLY","weekStart":"MONDAY","weeklyOtHours":40,"dailyOtHours":0,"roundingMinutes":0,
				 "allowManualEntries":true,"emailAlerts":false}
				""").andExpect(status().isOk());
		staffRecord(full, "Full-time", today.minusYears(4));
		staffRecord(part, "Part-time", today.minusYears(1));
	}

	/* ── Helpers ────────────────────────────────────────────────────── */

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

	private void staffRecord(Person p, String type, LocalDate start) {
		StaffMember s = new StaffMember();
		s.setOrganizationId(org);
		s.setUserId(p.id());
		s.setFirstName(p.name().split(" ")[0]);
		s.setLastName(p.name().split(" ")[1]);
		s.setJobTitle("Front desk");
		s.setCategory("Staff");
		s.setEmploymentType(type);
		s.setStartDate(start);
		staffRepo.saveAndFlush(s);
	}

	private void setStart(Person p, LocalDate start) {
		StaffMember s = staffRepo.findByOrganizationIdAndUserId(org, p.id()).orElseThrow();
		s.setStartDate(start);
		staffRepo.saveAndFlush(s);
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

	private JsonNode policies(Person who) throws Exception {
		return body(send(who, get("/api/v1/timeclock/time-off/policies"), null).andExpect(status().isOk()).andReturn());
	}

	private String policyId(String name) throws Exception {
		for (JsonNode p : policies(hr).get("policies")) {
			if (p.get("name").asText().equals(name)) {
				return p.get("id").asText();
			}
		}
		throw new AssertionError("No policy " + name);
	}

	private JsonNode person(Person who) throws Exception {
		for (JsonNode p : policies(hr).get("people")) {
			if (p.get("userId").asText().equals(who.id().toString())) {
				return p;
			}
		}
		throw new AssertionError("Not listed");
	}

	private JsonNode balance(Person who) throws Exception {
		return body(send(hr, get("/api/v1/timeclock/balances").param("userId", who.id().toString()), null).andExpect(status().isOk()).andReturn());
	}

	private void work(Person who, LocalDate day, int from, int to) throws Exception {
		send(hr, post("/api/v1/timeclock/entries"), """
				{"userId":"%s","clockIn":"%sT%02d:00:00Z","clockOut":"%sT%02d:00:00Z","breakMinutes":0,"reason":"Paper timesheet"}
				""".formatted(who.id(), day, from, day, to)).andExpect(status().isCreated());
	}

	private void approveWeek(Person who) throws Exception {
		send(hr, post("/api/v1/timeclock/timesheet/approve"), "{\"userId\":\"" + who.id() + "\",\"periodStart\":\"" + lastMonday + "\"}")
				.andExpect(status().isOk());
	}

	private ResultActions ask(Person who, String type, LocalDate from, LocalDate to, int hours) throws Exception {
		return send(who, post("/api/v1/timeclock/pto"), """
				{"type":"%s","startDate":"%s","endDate":"%s","hours":%d}""".formatted(type, from, to, hours));
	}

	/** A full policy body; {@code extra} overrides fields (JSON fragment, leading comma). */
	private static String policy(String name, String types, String ptoMethod, Object ptoRate, String extra) {
		return """
				{"name":"%s","employmentTypes":%s,"ptoMethod":"%s","ptoRate":%s,"sickMethod":"PER_HOUR","sickRate":30,"holidayHours":8%s}
				""".formatted(name, types, ptoMethod, ptoRate, extra);
	}

	/* ── Policies ───────────────────────────────────────────────────── */

	@Test
	void policiesArePickedFromTheStaffRecordAndEarnAtTheirOwnRate() throws Exception {
		// The practice starts with one "Everyone" default policy; staff can't see policies.
		send(full, get("/api/v1/timeclock/time-off/policies"), null).andExpect(status().isForbidden());
		JsonNode start = policies(hr);
		assertThat(start.get("policies")).hasSize(1);
		assertThat(start.get("policies").get(0).get("isDefault").asBoolean()).isTrue();
		assertThat(start.get("employmentTypes").toString()).contains("Full-time", "Part-time");

		// HR (not only the owner) sets up two policies; full-time staff earn more after 3 years.
		send(hr, post("/api/v1/timeclock/time-off/policies"),
				policy("Full-time", "[\"Full-time\"]", "PER_HOUR", 20, ",\"ptoTiers\":[{\"afterYears\":3,\"rate\":10}]"))
				.andExpect(status().isCreated());
		send(hr, post("/api/v1/timeclock/time-off/policies"), policy("Part-time", "[\"part time\"]", "PER_HOUR", 40, ""))
				.andExpect(status().isCreated());
		// One employment type can only be on one policy.
		send(hr, post("/api/v1/timeclock/time-off/policies"), policy("Dup", "[\"Full-time\"]", "PER_HOUR", 20, ""))
				.andExpect(status().isConflict());
		// Rates must make sense.
		send(hr, post("/api/v1/timeclock/time-off/policies"), policy("Bad", "[]", "PER_HOUR", 0, "")).andExpect(status().isBadRequest());

		assertThat(person(full).get("policyName").asText()).isEqualTo("Full-time");
		assertThat(person(full).get("source").asText()).isEqualTo("EMPLOYMENT_TYPE");
		assertThat(person(part).get("policyName").asText()).isEqualTo("Part-time");
		assertThat(person(hr).get("policyName").asText()).isEqualTo("Everyone");
		assertThat(person(hr).get("source").asText()).isEqualTo("DEFAULT");

		// 40 hours each, approved: full-time (4+ years) earns 1 per 10 = 4; part-time 1 per 40 = 1.
		for (int i = 0; i < 5; i++) {
			work(full, lastMonday.plusDays(i), 9, 17);
			work(part, lastMonday.plusDays(i), 9, 17);
		}
		approveWeek(full);
		approveWeek(part);
		assertThat(balance(full).get("banks").get(0).get("earned").decimalValue()).isEqualByComparingTo("4");
		assertThat(balance(full).get("banks").get(0).get("rate").decimalValue()).isEqualByComparingTo("10");
		assertThat(balance(full).get("policyName").asText()).isEqualTo("Full-time");
		assertThat(balance(part).get("banks").get(0).get("earned").decimalValue()).isEqualByComparingTo("1");
		assertThat(balance(part).get("banks").get(1).get("earned").decimalValue()).isEqualByComparingTo("1.33");

		// Placing someone by hand wins; clearing it goes back to the automatic match.
		String fullId = policyId("Full-time");
		send(hr, post("/api/v1/timeclock/time-off/policies/assign"), "{\"userId\":\"" + part.id() + "\",\"policyId\":\"" + fullId + "\"}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.source").value("MANUAL"));
		send(hr, post("/api/v1/timeclock/time-off/policies/assign"), "{\"userId\":\"" + part.id() + "\",\"policyId\":null}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.policyName").value("Part-time"));

		// The default policy can't be deleted; another one can (its people fall back to the default).
		send(hr, delete("/api/v1/timeclock/time-off/policies/"
				+ policyId("Everyone")), null).andExpect(status().isConflict());
		send(hr, delete("/api/v1/timeclock/time-off/policies/"
				+ policyId("Part-time")), null).andExpect(status().isNoContent());
		assertThat(person(part).get("policyName").asText()).isEqualTo("Everyone");
	}

	@Test
	void yearlyHoursAreGrantedAutomaticallyAndNewHiresGetTheirShare() throws Exception {
		LocalDate jan1 = LocalDate.of(today.getYear(), 1, 1);
		LocalDate hired = today.minusDays(10).isBefore(jan1) ? jan1.plusDays(1) : today.minusDays(10);
		setStart(part, hired);
		send(hr, post("/api/v1/timeclock/time-off/policies"), policy("Part-time", "[\"Part-time\"]", "YEARLY", 80, ""))
				.andExpect(status().isCreated());
		send(hr, post("/api/v1/timeclock/time-off/policies"), policy("Full-time", "[\"Full-time\"]", "YEARLY", 80, ""))
				.andExpect(status().isCreated());

		// Long-serving staff: the full 80. Joined this year: their share of the year.
		assertThat(balance(full).get("banks").get(0).get("earned").decimalValue()).isEqualByComparingTo("80");
		long all = ChronoUnit.DAYS.between(jan1, jan1.plusYears(1));
		long left = ChronoUnit.DAYS.between(hired.isAfter(jan1) ? hired : jan1, jan1.plusYears(1));
		BigDecimal share = hired.isAfter(jan1)
				? BigDecimal.valueOf(80).multiply(BigDecimal.valueOf(left)).divide(BigDecimal.valueOf(all), 2, RoundingMode.HALF_UP)
				: BigDecimal.valueOf(80);
		assertThat(balance(part).get("banks").get(0).get("earned").decimalValue()).isEqualByComparingTo(share);

		// Running the yearly job again changes nothing.
		balances.runYear(org, today);
		balances.runYear(org, today);
		assertThat(balance(full).get("banks").get(0).get("earned").decimalValue()).isEqualByComparingTo("80");
	}

	@Test
	void waitingPeriodBlocksTimeOffForNewHires() throws Exception {
		setStart(part, today.minusDays(10));
		send(hr, post("/api/v1/timeclock/time-off/policies"),
				policy("Part-time", "[\"Part-time\"]", "PER_HOUR", 40, ",\"ptoWaitingDays\":90")).andExpect(status().isCreated());
		LocalDate soon = today.plusDays(20);
		ask(part, "VACATION", soon, soon, 8).andExpect(status().isConflict())
				.andExpect(jsonPath("$.message").value(containsString("90 days after your start date")));
		// Sick time has no waiting period here.
		ask(part, "SICK", soon, soon, 8).andExpect(status().isCreated());
		assertThat(balance(part).get("banks").get(0).get("usableFrom").asText()).isEqualTo(today.plusDays(80).toString());
	}

	@Test
	void hoursOverTheCarryoverLimitExpireAtTheStartOfTheYear() throws Exception {
		send(hr, post("/api/v1/timeclock/time-off/policies"),
				policy("Full-time", "[\"Full-time\"]", "PER_HOUR", 20, ",\"ptoCarryover\":8")).andExpect(status().isCreated());
		send(hr, post("/api/v1/timeclock/balances/adjust"), "{\"userId\":\"" + full.id() + "\",\"bank\":\"PTO\",\"hours\":40,\"note\":\"Starting balance\"}")
				.andExpect(status().isOk());
		// Pretend the policy and the hours are from last year.
		int year = today.getYear();
		jdbc.update("update tc_pto_policies set created_at = ? where organization_id = ?",
				java.sql.Timestamp.valueOf(LocalDate.of(year - 1, 6, 1).atStartOfDay()), org);
		jdbc.update("update tc_balance_ledger set created_at = ? where organization_id = ?",
				java.sql.Timestamp.valueOf(LocalDate.of(year - 1, 12, 1).atStartOfDay()), org);

		BalanceService.YearResult r = balances.runYear(org, LocalDate.of(year, 1, 5));
		assertThat(r.expired()).isEqualTo(1);
		JsonNode b = balance(full);
		assertThat(b.get("banks").get(0).get("available").decimalValue()).isEqualByComparingTo("8");
		assertThat(b.get("history").get(0).get("kind").asText()).isEqualTo("EXPIRED");
		// Once only.
		assertThat(balances.runYear(org, LocalDate.of(year, 1, 6)).expired()).isZero();
		// Too long after the year started: not applied (a policy added mid-year doesn't wipe balances).
		assertThat(balances.runYear(org, LocalDate.of(year, 3, 1)).expired()).isZero();
	}

	/* ── Holidays ───────────────────────────────────────────────────── */

	@Test
	void holidaysArePaidAutomaticallyWithAPremiumForWorkingAndComeBackNextYear() throws Exception {
		// US holidays on their real dates
		int year = 2027;
		JsonNode h = body(send(hr, get("/api/v1/timeclock/time-off/holidays").param("year", String.valueOf(year)), null)
				.andExpect(status().isOk()).andReturn());
		String thanksgiving = null;
		for (JsonNode p : h.get("presets")) {
			if (p.get("key").asText().equals("US_THANKSGIVING")) {
				thanksgiving = p.get("date").asText();
			}
			if (p.get("key").asText().equals("FIXED_07_04")) {
				assertThat(p.get("date").asText()).isEqualTo("2027-07-05"); // July 4 2027 is a Sunday
			}
		}
		assertThat(thanksgiving).isEqualTo("2027-11-25");
		send(hr, post("/api/v1/timeclock/time-off/holidays/presets"), "{\"year\":2027,\"keys\":[\"US_THANKSGIVING\",\"FIXED_12_25\"]}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.added").value(2));
		// Next year's are added by the yearly job, on next year's dates.
		holidays.rollForward(LocalDate.of(2027, 12, 1));
		JsonNode next = body(send(hr, get("/api/v1/timeclock/time-off/holidays").param("year", "2028"), null).andReturn());
		assertThat(next.get("holidays").toString()).contains("2028-11-23", "2028-12-25");

		// A holiday last Monday: paid to everyone on a policy that pays holidays.
		send(hr, post("/api/v1/timeclock/time-off/holidays"), "{\"name\":\"Clinic day\",\"date\":\"" + lastMonday + "\",\"recurring\":false}")
				.andExpect(status().isCreated());
		send(hr, post("/api/v1/timeclock/time-off/holidays"), "{\"name\":\"Twice\",\"date\":\"" + lastMonday + "\"}")
				.andExpect(status().isConflict());
		// Working it pays double under the default policy.
		policies(hr);
		send(hr, put("/api/v1/timeclock/time-off/policies/" + policyId("Everyone")),
				policy("Everyone", "[]", "NONE", "null", ",\"isDefault\":true,\"holidayWorkMultiplier\":2")).andExpect(status().isOk());
		send(hr, post("/api/v1/timeclock/pay-rates"), "{\"userId\":\"" + full.id() + "\",\"effectiveFrom\":\"" + lastMonday.minusDays(30)
				+ "\",\"hourlyRate\":20}").andExpect(status().isOk());
		work(full, lastMonday, 9, 17);

		send(hr, get("/api/v1/timeclock/timesheet").param("userId", full.id().toString()).param("periodStart", lastMonday.toString()), null)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.totals.ptoMinutes").value(480))
				.andExpect(jsonPath("$.days[0].timeOff[0]").value("Holiday: Clinic day"));
		// 8 worked (160) + 8 holiday pay (160) + 8 x 20 x (2 - 1) premium (160)
		send(hr, get("/api/v1/timeclock/payroll").param("from", lastMonday.toString()), null)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.rows[?(@.userId=='" + full.id() + "')].holidayPay").value(160.0))
				.andExpect(jsonPath("$.rows[?(@.userId=='" + full.id() + "')].grossPay").value(480.0));
	}

	/* ── Rules ──────────────────────────────────────────────────────── */

	@Test
	void timeOffRulesAndAutoApproval() throws Exception {
		send(full, put("/api/v1/timeclock/time-off/rules"), "{\"autoApprove\":true}").andExpect(status().isForbidden());
		send(hr, put("/api/v1/timeclock/time-off/rules"), "{\"autoApprove\":true,\"maxOffPerDay\":1,\"minNoticeDays\":14,\"removeShifts\":true}")
				.andExpect(status().isOk()).andExpect(jsonPath("$.autoApprove").value(true));
		LocalDate a = today.plusDays(30);
		send(hr, post("/api/v1/timeclock/time-off/blackouts"), "{\"name\":\"Year-end audit\",\"startDate\":\"" + a.plusDays(10)
				+ "\",\"endDate\":\"" + a.plusDays(12) + "\"}").andExpect(status().isCreated());

		// Notice and blackout dates apply to vacation, not to sick time.
		ask(full, "VACATION", today.plusDays(3), today.plusDays(3), 8).andExpect(status().isConflict())
				.andExpect(jsonPath("$.message").value(containsString("14 days' notice")));
		ask(full, "VACATION", a.plusDays(11), a.plusDays(11), 8).andExpect(status().isConflict())
				.andExpect(jsonPath("$.message").value(containsString("Year-end audit")));
		ask(full, "SICK", today.plusDays(3), today.plusDays(3), 8).andExpect(status().isCreated());

		// Scheduled shift that day goes away when the time off is approved.
		send(hr, post("/api/v1/timeclock/schedule"), """
				{"userId":"%s","startsAt":"%sT09:00:00Z","endsAt":"%sT17:00:00Z"}""".formatted(full.id(), a, a)).andExpect(status().isCreated());

		// Passes every rule: approved straight away.
		ask(full, "VACATION", a, a, 8).andExpect(status().isCreated())
				.andExpect(jsonPath("$.status").value("APPROVED"))
				.andExpect(jsonPath("$.decidedByName").value("Automatic"));
		send(hr, get("/api/v1/timeclock/schedule").param("from", a.toString()).param("to", a.toString()), null)
				.andExpect(jsonPath("$.shifts.length()").value(0));

		// Same day for someone else: over the limit, so it waits for a person, with the reason.
		MvcResult waiting = ask(part, "VACATION", a, a, 8).andExpect(status().isCreated())
				.andExpect(jsonPath("$.status").value("PENDING")).andReturn();
		String id = body(waiting).get("id").asText();
		send(hr, get("/api/v1/timeclock/pto").param("scope", "team"), null)
				.andExpect(jsonPath("$[?(@.id=='" + id + "')].ruleNote").value(hasItem(containsString("limit 1"))));

		// The calendar: managers see names, staff see only their own plus the count.
		send(hr, get("/api/v1/timeclock/time-off/calendar").param("from", a.toString()).param("to", a.plusDays(20).toString()), null)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.items.length()").value(2))
				.andExpect(jsonPath("$.offCount['" + a + "']").value(1))
				.andExpect(jsonPath("$.blackouts[0].name").value("Year-end audit"));
		send(part, get("/api/v1/timeclock/time-off/calendar").param("from", a.toString()).param("to", a.plusDays(20).toString()), null)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.team").value(false))
				.andExpect(jsonPath("$.items.length()").value(1))
				.andExpect(jsonPath("$.offCount['" + a + "']").value(1));
	}
}
