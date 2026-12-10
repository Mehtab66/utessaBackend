package com.crm.crm_backend.timeclock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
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
import com.crm.crm_backend.timeclock.application.AttendanceService;
import com.crm.crm_backend.timeclock.domain.TcSettings;
import com.crm.crm_backend.timeclock.domain.TimeEntry;
import com.crm.crm_backend.timeclock.infrastructure.TcSettingsRepository;
import com.crm.crm_backend.timeclock.infrastructure.TimeEntryRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

/**
 * Phase 4, attendance points that keep themselves: late, early leave, no-show and missed clock-out points
 * from the schedule and punches; corrected time excuses the point; steps alert once and clear; excusing,
 * acknowledging, and earning points back.
 */
@AutoConfigureMockMvc
class AttendancePointsIntegrationTest extends BillingIntegrationTestBase {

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
	TcSettingsRepository settingsRepo;
	@Autowired
	AttendanceService attendance;

	UUID org;
	Person owner;
	Person fran;
	Person pat;
	Person rio;
	LocalDate yesterday;

	record Person(UUID id, Cookie session, String name) {
	}

	@BeforeEach
	void setUp() throws Exception {
		org = practice(1).getId();
		owner = person("OWNER", "Olivia Owner");
		fran = person("FRONT", "Fran Fulltime");
		pat = person("FRONT", "Pat Parttime");
		rio = person("FRONT", "Rio Perdiem");
		yesterday = LocalDate.now(ZoneOffset.UTC).minusDays(1);
		send(owner, put("/api/v1/timeclock/settings"), """
				{"timezone":"UTC","payPeriod":"WEEKLY","weekStart":"MONDAY","weeklyOtHours":40,"roundingMinutes":0,
				 "allowManualEntries":true,"emailAlerts":false,"lateGraceMinutes":5}
				""").andExpect(status().isOk());
		send(owner, put("/api/v1/timeclock/attendance/rules"), """
				{"enabled":true,"latePoints":0.5,"leftEarlyPoints":0.5,"noShowPoints":2,"missedPunchPoints":0.25,
				 "pointsExpireDays":90,"earnBackDays":0,"earnBackPoints":0.5,"tellStaff":true,
				 "steps":[{"points":1,"label":"Coaching talk"},{"points":2,"label":"Written warning"}]}
				""").andExpect(status().isOk());
		// count from a few days back (saving the rules starts counting today)
		TcSettings s = settingsRepo.findById(org).orElseThrow();
		s.setAttendanceSince(yesterday.minusDays(2));
		settingsRepo.saveAndFlush(s);

		for (Person p : List.of(fran, pat, rio)) {
			send(owner, post("/api/v1/timeclock/schedule"), """
					{"userId":"%s","startsAt":"%sT09:00:00Z","endsAt":"%sT17:00:00Z"}""".formatted(p.id(), yesterday, yesterday))
					.andExpect(status().isCreated());
		}
		raw(fran, yesterday, 9, 20, 17, 0, false);     // 20 min late
		raw(rio, yesterday, 9, 0, 15, 0, false);       // left 2h early
		raw(fran, yesterday.minusDays(1), 9, 0, 21, 0, true); // missed clock-out, closed automatically
		// Pat never clocked in: no-show
	}

	@Test
	void pointsAddThemselvesStepsAlertAndCorrectionsExcuse() throws Exception {
		Instant now = Instant.now();
		assertThat(attendance.run(org, now)).isEqualTo(4);
		assertThat(attendance.run(org, now)).isZero(); // never twice

		JsonNode team = body(send(owner, get("/api/v1/timeclock/attendance/team"), null).andExpect(status().isOk()).andReturn());
		assertThat(row(team, pat).get("points").decimalValue()).isEqualByComparingTo("2");
		assertThat(row(team, pat).get("noShow").asInt()).isEqualTo(1);
		assertThat(row(team, pat).get("currentStep").asText()).isEqualTo("Written warning");
		assertThat(row(team, fran).get("points").decimalValue()).isEqualByComparingTo("0.75");
		assertThat(row(team, rio).get("leftEarly").asInt()).isEqualTo(1);

		// one alert for the highest step reached, to managers and to Pat
		assertThat(titles(owner)).containsOnlyOnce("Pat Parttime reached: Written warning").doesNotContain("Pat Parttime reached: Coaching talk");
		assertThat(titles(pat)).contains("Your attendance points: 2");

		// Pat sees and acknowledges their record
		JsonNode mine = body(send(pat, get("/api/v1/timeclock/attendance"), null).andExpect(status().isOk()).andReturn());
		assertThat(mine.get("notices")).hasSize(2);
		assertThat(mine.get("canManage").asBoolean()).isFalse();
		String notice = mine.get("notices").get(0).get("id").asText();
		send(pat, post("/api/v1/timeclock/attendance/notices/" + notice + "/acknowledge"), null).andExpect(status().isOk());
		send(fran, post("/api/v1/timeclock/attendance/notices/" + notice + "/acknowledge"), null).andExpect(status().isForbidden());
		send(pat, get("/api/v1/timeclock/attendance/team"), null).andExpect(status().isForbidden());

		// Pat's missing shift turns up (a fix): the no-show is excused on the next run and the steps clear
		raw(pat, yesterday, 9, 0, 17, 0, false);
		attendance.run(org, now);
		JsonNode after = body(send(owner, get("/api/v1/timeclock/attendance").param("userId", pat.id().toString()), null)
				.andExpect(status().isOk()).andReturn());
		assertThat(after.get("points").decimalValue()).isEqualByComparingTo("0");
		assertThat(after.get("events").get(0).get("excused").asBoolean()).isTrue();
		assertThat(after.get("events").get(0).get("excuseNote").asText()).isEqualTo("The time was corrected");
		assertThat(after.get("notices").get(0).get("clearedAt").isNull()).isFalse();
	}

	@Test
	void managersExcuseAndAddPointsAndCleanStretchesEarnBack() throws Exception {
		Instant now = Instant.now();
		attendance.run(org, now);
		JsonNode franView = body(send(owner, get("/api/v1/timeclock/attendance").param("userId", fran.id().toString()), null)
				.andExpect(status().isOk()).andReturn());
		String late = null;
		for (JsonNode ev : franView.get("events")) {
			if ("LATE".equals(ev.get("kind").asText())) {
				late = ev.get("id").asText();
			}
		}
		send(owner, post("/api/v1/timeclock/attendance/events/" + late + "/excuse"), "{}").andExpect(status().isBadRequest());
		send(fran, post("/api/v1/timeclock/attendance/events/" + late + "/excuse"), """
				{"note":"mine"}""").andExpect(status().isForbidden());
		send(owner, post("/api/v1/timeclock/attendance/events/" + late + "/excuse"), """
				{"note":"Traffic accident on the highway"}""").andExpect(status().isOk());

		// a manager adds a point by hand
		send(owner, post("/api/v1/timeclock/attendance/events"), """
				{"userId":"%s","date":"%s","points":1,"note":"Left the front desk empty"}""".formatted(rio.id(), yesterday))
				.andExpect(status().isCreated());
		JsonNode team = body(send(owner, get("/api/v1/timeclock/attendance/team"), null).andExpect(status().isOk()).andReturn());
		assertThat(row(team, fran).get("points").decimalValue()).isEqualByComparingTo("0.25");
		assertThat(row(team, rio).get("points").decimalValue()).isEqualByComparingTo("1.5");

		// one clean day earns half a point back (never below zero)
		send(owner, put("/api/v1/timeclock/attendance/rules"), """
				{"earnBackDays":1,"earnBackPoints":0.5}""").andExpect(status().isOk());
		attendance.run(org, now);
		team = body(send(owner, get("/api/v1/timeclock/attendance/team"), null).andExpect(status().isOk()).andReturn());
		assertThat(row(team, fran).get("points").decimalValue()).isEqualByComparingTo("0");
		assertThat(row(team, rio).get("points").decimalValue()).isEqualByComparingTo("1"); // last point was yesterday: one clean day, half a point back
	}

	/* ── Helpers ────────────────────────────────────────────────────── */

	private void raw(Person who, LocalDate day, int inH, int inM, int outH, int outM, boolean autoClosed) {
		TimeEntry e = new TimeEntry();
		e.setOrganizationId(org);
		e.setUserId(who.id());
		e.setClockIn(day.atTime(inH, inM).toInstant(ZoneOffset.UTC));
		e.setClockOut(day.atTime(outH, outM).toInstant(ZoneOffset.UTC));
		e.setAutoClosed(autoClosed);
		entryRepo.saveAndFlush(e);
	}

	private static JsonNode row(JsonNode team, Person who) {
		for (JsonNode r : team.get("rows")) {
			if (r.get("userId").asText().equals(who.id().toString())) {
				return r;
			}
		}
		throw new AssertionError("No row for " + who.name());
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
