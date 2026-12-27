package com.crm.crm_backend.automations.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.billing.application.EntitlementService;
import com.crm.crm_backend.operations.domain.EmploymentStatus;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.crm.crm_backend.tools.application.AiClient;

import jakarta.servlet.http.Cookie;

/** The cases of the plan for job J and the weekly review of job K, with AI on, off and failing. */
@AutoConfigureMockMvc
@TestPropertySource(properties = "assistant.jobs-monthly-limit=5")
class AiEmailsIntegrationTest extends BillingIntegrationTestBase {

	private static final ZoneId ZONE = ZoneId.of("America/New_York");
	/** Next week, so visits lie ahead. */
	private static final LocalDate MON = LocalDate.now().with(TemporalAdjusters.next(DayOfWeek.MONDAY));
	private static final String AI_NOTE = "written by AI";

	@MockitoBean
	AiClient ai;
	@Autowired
	AiEmails jobs;
	@Autowired
	StaffMemberRepository staff;
	@Autowired
	EntitlementService entitlements;
	@Autowired
	JdbcTemplate jdbc;
	@Autowired
	MockMvc mvc;

	UUID org;
	Cookie owner;
	UUID ownerId;

	@BeforeEach
	void setUp() {
		org = practice(1).getId();
		owner = memberSession(org, "OWNER");
		ownerId = last("OWNER");
		for (Automation a : Automation.values()) {
			jdbc.update("""
					INSERT INTO automation_settings (organization_id, automation_key, enabled) SELECT id, ?, FALSE FROM organizations WHERE id <> ?
					ON CONFLICT (organization_id, automation_key) DO UPDATE SET enabled = FALSE WHERE automation_settings.enabled IS DISTINCT FROM FALSE
					""", a.key(), org);
		}
		aiIs(true, true);
		says("the 2 late referrals, they have waited the longest.");
	}

	/* ── helpers ─────────────────────────────────────────────────────── */

	private void aiIs(boolean configured, boolean baa) {
		when(ai.status(any())).thenReturn(new AiClient.Status(configured, baa));
	}

	private void says(String answer) {
		when(ai.ask(eq(org), anyString(), anyString(), any(), anyLong())).thenReturn(answer);
	}

	private void fails() {
		when(ai.ask(eq(org), anyString(), anyString(), any(), anyLong())).thenThrow(ApiException.badRequest("The AI could not be reached."));
	}

	private void asked(int n) {
		verify(ai, n == 0 ? never() : times(n)).ask(eq(org), anyString(), anyString(), any(), anyLong());
	}

	private UUID last(String role) {
		return jdbc.queryForObject("SELECT user_id FROM memberships WHERE organization_id = ? AND role::text = ? ORDER BY created_at DESC LIMIT 1", UUID.class, org, role);
	}

	private static Instant at(LocalDate day, int hour, int minute) {
		return day.atTime(hour, minute).atZone(ZONE).toInstant();
	}

	private void modules(String... keys) {
		var o = organizations.findById(org).orElseThrow();
		o.setEnabledServices(new java.util.HashSet<>(Set.of(keys)));
		organizations.saveAndFlush(o);
		entitlements.evict(org);
	}

	private List<String> subjects(UUID user) {
		return jdbc.queryForList("SELECT subject FROM automation_emails WHERE organization_id = ? AND user_id = ?", String.class, org, user);
	}

	private String body(UUID user) {
		return jdbc.queryForObject("SELECT body FROM automation_emails WHERE organization_id = ? AND user_id = ?", String.class, org, user);
	}

	private int drafts() {
		return jdbc.queryForObject("SELECT COUNT(*) FROM automation_drafts WHERE organization_id = ?", Integer.class, org);
	}

	private String name() {
		return jdbc.queryForObject("SELECT name FROM organizations WHERE id = ?", String.class, org);
	}

	private UUID patient() {
		UUID id = UUID.randomUUID();
		jdbc.update("INSERT INTO crm_patients (id, organization_id, first_name, last_name, full_name) VALUES (?, ?, 'Maria', 'Secret', 'Maria Secret')", id, org);
		return id;
	}

	private UUID visit(Instant when, String status) {
		UUID id = UUID.randomUUID();
		jdbc.update("INSERT INTO crm_appointments (id, organization_id, patient_id, title, starts_at, status) VALUES (?, ?, ?, 'Visit', ?, ?::crm_appointment_status)",
				id, org, patient(), Timestamp.from(when), status);
		return id;
	}

	private UUID referral(Instant created, LocalDate due) {
		UUID id = UUID.randomUUID();
		jdbc.update("INSERT INTO crm_referrals (id, organization_id, patient_id, due_on, created_at) VALUES (?, ?, ?, ?, ?)", id, org, patient(),
				due == null ? null : Date.valueOf(due), Timestamp.from(created));
		return id;
	}

	private void sample(UUID id) {
		jdbc.update("INSERT INTO crm_sample_records (organization_id, entity_type, entity_id) VALUES (?, 'TEST', ?)", org, id);
	}

	private void timeOff(String status) {
		jdbc.update("INSERT INTO tc_pto_requests (id, organization_id, user_id, pto_type, start_date, end_date, hours, status) VALUES (?, ?, ?, 'VACATION', ?, ?, 8, ?)",
				UUID.randomUUID(), org, ownerId, Date.valueOf(MON.plusDays(9)), Date.valueOf(MON.plusDays(9)), status);
	}

	private void busyMonday() {
		visit(at(MON, 0, 30), "SCHEDULED");
		visit(at(MON, 23, 30), "CONFIRMED");
		visit(at(MON, 10, 0), "CANCELLED");
		visit(at(MON.plusDays(1), 0, 30), "SCHEDULED");
		sample(visit(at(MON, 11, 0), "SCHEDULED"));
		referral(at(MON.minusDays(20), 9, 0), MON.minusDays(6));
		referral(at(MON.minusDays(20), 9, 0), MON.minusDays(1));
		referral(at(MON.minusDays(20), 9, 0), MON);
		sample(referral(at(MON.minusDays(20), 9, 0), MON.minusDays(3)));
		jdbc.update("INSERT INTO crm_faxes (id, organization_id, direction, status) VALUES (?, ?, 'IN', 'RECEIVED')", UUID.randomUUID(), org);
		StaffMember m = new StaffMember();
		m.setOrganizationId(org);
		m.setFirstName("Dr.");
		m.setLastName("Hidden");
		m.setJobTitle("Physician");
		m.setCategory("Provider");
		m.setProvider(true);
		m.setStatus(EmploymentStatus.ACTIVE);
		m.setLicenseNumber("L-1");
		m.setLicenseExpiresOn(MON.plusDays(5));
		TenantContext.callAs(org, () -> staff.saveAndFlush(m));
		timeOff("PENDING");
		timeOff("APPROVED");
		UUID project = UUID.randomUUID();
		jdbc.update("INSERT INTO pm_projects (id, organization_id, name, owner_user_id) VALUES (?, ?, 'P', ?)", project, org, ownerId);
		UUID state = UUID.randomUUID();
		jdbc.update("INSERT INTO pm_statuses (id, organization_id, name) VALUES (?, ?, 'To do')", state, org);
		for (LocalDate due : List.of(MON, MON, MON.plusDays(1))) {
			jdbc.update("INSERT INTO pm_tasks (id, organization_id, project_id, title, status_id, due_date) VALUES (?, ?, ?, 'Secret title', ?, ?)", UUID.randomUUID(), org,
					project, state, Date.valueOf(due));
		}
	}

	/* ── J. Morning summary ──────────────────────────────────────────── */

	@Test
	void theSummaryCountsEveryModuleAndAiWritesOneLine() {
		busyMonday();
		jobs.morning(at(MON, 6, 59));
		assertThat(subjects(ownerId)).as("before 7:00").isEmpty();
		jobs.morning(at(MON, 7, 0));
		jobs.morning(at(MON, 7, 20));
		assertThat(subjects(ownerId)).containsExactly("Your day at " + name() + ": 4 things need you");
		assertThat(body(ownerId)).isEqualTo("""
				Good morning OWNER,

				Start with: the 2 late referrals, they have waited the longest.

				Patient Access: 2 visits today, 2 referrals late, 1 new fax
				Operations: 1 license or credential expires this week
				Time Clock: 1 time off request is waiting
				Projects: 2 tasks are due today

				The “Start with” line was written by AI. Please check before acting.

				— Utessa""");
		assertThat(drafts()).isZero();
		// The AI saw totals only
		ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
		verify(ai).ask(eq(org), sent.capture(), sent.capture(), any(), anyLong());
		assertThat(String.join("", sent.getAllValues())).contains("2 referrals late (up to 6 days past the due date)").doesNotContain("Secret").doesNotContain("Hidden")
				.doesNotContain(name());
	}

	@Test
	void withoutAiTheSummaryStillComes() {
		timeOff("PENDING");
		aiIs(false, true);
		jobs.morning(at(MON, 7, 0));
		assertThat(body(ownerId)).isEqualTo("Good morning OWNER,\n\nTime Clock: 1 time off request is waiting\n\n— Utessa");
		assertThat(subjects(ownerId)).containsExactly("Your day at " + name() + ": 1 thing needs you");
		aiIs(true, false);
		jobs.morning(at(MON.plusDays(1), 7, 0));
		assertThat(subjects(ownerId)).as("no BAA").hasSize(2);
		asked(0);
	}

	@Test
	void whenAiFailsTheSummaryStillComes() {
		timeOff("PENDING");
		fails();
		jobs.morning(at(MON, 7, 0));
		assertThat(body(ownerId)).doesNotContain("Start with").doesNotContain(AI_NOTE).contains("1 time off request is waiting");
		asked(1);
	}

	@Test
	void anAnswerWithWrongNumbersIsThrownAway() {
		String totals = "- 2 referrals late (up to 6 days past the due date)\n- 13 new faxes";
		assertThat(AiEmails.check("Start with: the 2 late referrals.", totals)).isEqualTo("the 2 late referrals.");
		assertThat(AiEmails.check("“the 13 new faxes.”", totals)).isEqualTo("the 13 new faxes.");
		for (String bad : List.of("the 3 late referrals.", "the two late referrals.", "see https://example.com now", "line one\nline two", "", "x".repeat(300))) {
			assertThat(AiEmails.check(bad, totals)).as(bad).isNull();
		}
	}

	@Test
	void nothingToReportMeansNoEmail() {
		visit(at(MON, 10, 0), "SCHEDULED");
		jobs.morning(at(MON, 7, 0));
		assertThat(subjects(ownerId)).as("visits alone need nobody").isEmpty();
		assertThat(drafts()).isZero();
		asked(0);
		timeOff("PENDING");
		jobs.morning(at(MON.minusDays(1), 9, 0));
		jobs.morning(at(MON.plusDays(5), 9, 0));
		assertThat(subjects(ownerId)).as("weekend").isEmpty();
	}

	@Test
	void onlyTheModulesOfThePracticeAreShown() {
		busyMonday();
		modules("tc");
		jobs.morning(at(MON, 7, 0));
		assertThat(body(ownerId)).contains("Time Clock: 1").doesNotContain("Patient Access").doesNotContain("Operations").doesNotContain("Projects");
	}

	@Test
	void aPracticeWithoutModulesGetsNothing() {
		timeOff("PENDING");
		modules();
		jobs.morning(at(MON, 7, 0));
		assertThat(subjects(ownerId)).isEmpty();
	}

	@Test
	void managersTurnItOnForThemselvesAndTheOwnerCanTurnItOff() throws Exception {
		timeOff("PENDING");
		Cookie manager = memberSession(org, "MANAGER");
		UUID managerId = last("MANAGER");
		Cookie front = memberSession(org, "FRONT");
		mvc.perform(get("/api/v1/automations/mine").cookie(owner)).andExpect(jsonPath("$.available").value(true)).andExpect(jsonPath("$.on").value(true));
		mvc.perform(get("/api/v1/automations/mine").cookie(manager)).andExpect(jsonPath("$.available").value(true)).andExpect(jsonPath("$.on").value(false));
		mvc.perform(get("/api/v1/automations/mine").cookie(front)).andExpect(jsonPath("$.available").value(false));
		mvc.perform(mine(front, true)).andExpect(status().isForbidden());
		mvc.perform(mine(manager, true)).andExpect(status().isOk()).andExpect(jsonPath("$.on").value(true));
		mvc.perform(mine(owner, false)).andExpect(status().isOk()).andExpect(jsonPath("$.on").value(false));
		jobs.morning(at(MON, 7, 0));
		assertThat(subjects(ownerId)).isEmpty();
		assertThat(subjects(managerId)).hasSize(1);

		// Turned off for the whole practice
		mvc.perform(put("/api/v1/automations/morning-summary").cookie(owner).contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}")).andExpect(status().isOk());
		mvc.perform(get("/api/v1/automations/mine").cookie(manager)).andExpect(jsonPath("$.available").value(false));
		jobs.morning(at(MON.plusDays(1), 7, 0));
		assertThat(subjects(managerId)).hasSize(1);
	}

	private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder mine(Cookie who, boolean on) {
		return put("/api/v1/automations/mine").cookie(who).contentType(MediaType.APPLICATION_JSON).content("{\"on\":" + on + "}");
	}

	@Test
	void aManagerSeesOnlyThePagesOfTheirRole() throws Exception {
		busyMonday();
		Cookie manager = memberSession(org, "MANAGER");
		UUID managerId = last("MANAGER");
		mvc.perform(mine(manager, true)).andExpect(status().isOk());
		jdbc.update("INSERT INTO org_role_permissions (id, organization_id, role, permissions) VALUES (gen_random_uuid(), ?, 'MANAGER', '[\"tcadmin\"]'::jsonb)", org);
		roles.evict(org);
		jobs.morning(at(MON, 7, 0));
		assertThat(body(managerId)).contains("Time Clock").doesNotContain("Patient Access").doesNotContain("Projects").doesNotContain("referral");
		asked(2);
	}

	@Autowired
	com.crm.crm_backend.organization.application.RolePermissions roles;

	/* ── The monthly limit ───────────────────────────────────────────── */

	@Test
	void afterTheMonthlyLimitAiWaitsAndTheRestGoesOn() {
		timeOff("PENDING");
		jdbc.update("INSERT INTO ai_job_use (organization_id, month, used) VALUES (?, ?, 4)", org, Date.valueOf(LocalDate.now(ZONE).withDayOfMonth(1)));
		says("the time off request.");
		jobs.morning(at(MON, 7, 0));
		assertThat(body(ownerId)).contains("Start with");
		jdbc.update("DELETE FROM automation_emails WHERE organization_id = ?", org);
		jobs.morning(at(MON.plusDays(1), 7, 0));
		assertThat(body(ownerId)).doesNotContain("Start with").contains("Time Clock");
		asked(1);
		old();
		calls(31, 18);
		jobs.weekly(at(MON, 8, 0));
		assertThat(subjects(ownerId)).as("the review waits").hasSize(1);
	}

	/* ── K. Weekly review ────────────────────────────────────────────── */

	private void old() {
		jdbc.update("UPDATE organizations SET created_at = NOW() - INTERVAL '200 days' WHERE id = ?", org);
	}

	/** {@code before} in each of the 4 weeks, {@code last} in the last one. */
	private void calls(int before, int last) {
		for (int week = 5; week >= 1; week--) {
			for (int n = 0; n < (week == 1 ? last : before); n++) {
				jdbc.update("INSERT INTO crm_rc_calls (id, organization_id, rc_record_id, direction, missed, started_at) VALUES (?, ?, ?, 'INBOUND', TRUE, ?)", UUID.randomUUID(), org,
						UUID.randomUUID().toString(), Timestamp.from(at(MON.minusWeeks(week).plusDays(n % 5), 10, 0)));
			}
		}
	}

	private void scheduled(LocalDate booked, int days) {
		UUID id = referral(at(booked.minusDays(days), 9, 0), null);
		jdbc.update("INSERT INTO crm_referral_events (id, organization_id, referral_id, from_status, to_status, source, created_at) VALUES (?, ?, ?, 'RECEIVED', 'SCHEDULED', 'STAFF', ?)",
				UUID.randomUUID(), org, id, Timestamp.from(at(booked, 9, 0)));
	}

	@Test
	void onMondayTheOwnerReadsWhatChanged() {
		old();
		calls(31, 18);
		for (int i = 0; i < 3; i++) {
			scheduled(MON.minusDays(4), 6);
			scheduled(MON.minusDays(15), 4);
		}
		says("check who is assigned to new referrals on Fridays.");
		jobs.weekly(at(MON, 7, 59));
		jobs.weekly(at(MON.plusDays(1), 9, 0));
		assertThat(subjects(ownerId)).isEmpty();
		jobs.weekly(at(MON.plusDays(7), 7, 0));
		jdbc.update("UPDATE automation_settings SET last_day = NULL WHERE organization_id = ?", org);
		jobs.weekly(at(MON, 8, 0));
		jobs.weekly(at(MON, 8, 20));
		assertThat(subjects(ownerId)).containsExactly("Last week at " + name());
		assertThat(body(ownerId)).startsWith("Hi OWNER,\n\nWhat changed:\n• Referrals took 6 days to schedule. It was 4 days before.\n")
				.contains("• Missed calls went down from 31 to 18.")
				.contains("\n\nYou could try: check who is assigned to new referrals on Fridays.\n\nThe “You could try” line was written by AI from your totals. No patient names were used.\n\n— Utessa");
		asked(1);
	}

	@Test
	void noReviewWithoutAiOrEnoughWeeksOrChanges() {
		calls(31, 18);
		jdbc.update("UPDATE organizations SET created_at = ? WHERE id = ?", Timestamp.from(at(MON.minusWeeks(4), 0, 0)), org);
		jobs.weekly(at(MON, 8, 0));
		assertThat(subjects(ownerId)).as("a new practice").isEmpty();

		old();
		aiIs(true, false);
		again();
		assertThat(subjects(ownerId)).as("no BAA").isEmpty();

		aiIs(true, true);
		jdbc.update("DELETE FROM crm_rc_calls WHERE organization_id = ?", org);
		calls(20, 18);
		again();
		assertThat(subjects(ownerId)).as("nothing important").isEmpty();

		jdbc.update("DELETE FROM crm_rc_calls WHERE organization_id = ?", org);
		calls(20, 0);
		again();
		assertThat(subjects(ownerId)).as("no calls at all: the phone is not connected").isEmpty();

		jdbc.update("DELETE FROM crm_rc_calls WHERE organization_id = ? AND started_at < ?", org, Timestamp.from(at(MON.minusWeeks(2), 0, 0)));
		again();
		assertThat(subjects(ownerId)).as("the phone was connected 2 weeks ago").isEmpty();
		assertThat(drafts()).isZero();
		asked(0);
	}

	private void again() {
		jdbc.update("UPDATE automation_settings SET last_day = NULL WHERE organization_id = ?", org);
		jobs.weekly(at(MON, 8, 0));
	}

	@Test
	void whenAiFailsTheReviewIsTriedAgainAndThenComesWithoutTheIdea() {
		old();
		calls(31, 18);
		fails();
		jobs.weekly(at(MON, 8, 0));
		jobs.weekly(at(MON, 8, 5));
		asked(1);
		jobs.weekly(at(MON, 8, 10));
		assertThat(subjects(ownerId)).isEmpty();
		jobs.weekly(at(MON, 8, 20));
		asked(3);
		assertThat(body(ownerId)).contains("Missed calls went down from 31 to 18.").doesNotContain("You could try").doesNotContain("AI");
		jobs.weekly(at(MON, 8, 30));
		assertThat(subjects(ownerId)).hasSize(1);
		assertThat(drafts()).isZero();
	}

	@Test
	void thePageTellsWhenAiIsMissing() throws Exception {
		mvc.perform(get("/api/v1/automations").cookie(owner)).andExpect(status().isOk())
				.andExpect(jsonPath("$.automations[?(@.key == 'weekly-review')].module").value("All modules"))
				.andExpect(jsonPath("$.automations[?(@.key == 'weekly-review')].hears[0]").value("OWNER Tester"))
				.andExpect(jsonPath("$.automations[?(@.key == 'morning-summary' && @.note != null)]").isEmpty());
		aiIs(false, false);
		mvc.perform(get("/api/v1/automations").cookie(owner))
				.andExpect(jsonPath("$.automations[?(@.key == 'weekly-review')].note").value("Not working yet: AI is not set up for your practice."));
	}
}
