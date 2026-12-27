package com.crm.crm_backend.automations.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.billing.application.EntitlementService;
import com.crm.crm_backend.crm.application.RingCentralService;
import com.crm.crm_backend.operations.domain.EmploymentStatus;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.shared.tenant.TenantContext;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.servlet.http.Cookie;

/** The cases of the plan for jobs G, H and I. */
@AutoConfigureMockMvc
class JoinedJobsIntegrationTest extends BillingIntegrationTestBase {

	private static final ZoneId ZONE = ZoneId.of("America/New_York");
	private static final LocalDate WED = LocalDate.now().plusMonths(1).with(TemporalAdjusters.next(DayOfWeek.WEDNESDAY));

	@MockitoBean
	JavaMailSender mail;
	@MockitoBean
	RingCentralService ringCentral;
	@Autowired
	JoinedJobs jobs;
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
	UUID project;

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
		when(mail.createMimeMessage()).thenAnswer(i -> new MimeMessage(Session.getInstance(new Properties())));
	}

	private UUID last(String role) {
		return jdbc.queryForObject("SELECT user_id FROM memberships WHERE organization_id = ? AND role::text = ? ORDER BY created_at DESC LIMIT 1", UUID.class, org, role);
	}

	private UUID member(String role) {
		memberSession(org, role);
		return last(role);
	}

	private static Instant at(LocalDate day, int hour, int minute) {
		return day.atTime(hour, minute).atZone(ZONE).toInstant();
	}

	private StaffMember provider(String last, LocalDate license, UUID login) {
		StaffMember m = new StaffMember();
		m.setOrganizationId(org);
		m.setFirstName("Dr.");
		m.setLastName(last);
		m.setJobTitle("Physician");
		m.setCategory("Provider");
		m.setProvider(true);
		m.setStatus(EmploymentStatus.ACTIVE);
		m.setLicenseNumber("L-1");
		m.setLicenseExpiresOn(license);
		m.setUserId(login);
		return save(m);
	}

	private StaffMember save(StaffMember m) {
		return TenantContext.callAs(org, () -> staff.saveAndFlush(m));
	}

	private void modules(String... keys) {
		var o = organizations.findById(org).orElseThrow();
		o.setEnabledServices(new java.util.HashSet<>(Set.of(keys)));
		organizations.saveAndFlush(o);
		entitlements.evict(org);
	}

	private List<String> subjects(UUID user) {
		return jdbc.queryForList("SELECT subject FROM automation_emails WHERE organization_id = ? AND user_id = ? ORDER BY created_at, id", String.class, org, user);
	}

	private String body(UUID user) {
		return jdbc.queryForObject("SELECT body FROM automation_emails WHERE organization_id = ? AND user_id = ? ORDER BY created_at DESC, id LIMIT 1", String.class, org, user);
	}

	private void clear() {
		jdbc.update("DELETE FROM automation_emails WHERE organization_id = ?", org);
		jdbc.update("DELETE FROM automation_alerts WHERE organization_id = ?", org);
	}

	/* ── G. Expiring credential becomes a task ──────────────────────── */

	private void chooseProject() {
		project = UUID.randomUUID();
		jdbc.update("INSERT INTO pm_projects (id, organization_id, name, owner_user_id) VALUES (?, ?, 'Renewals', ?)", project, org, ownerId);
		// Reading the settings page makes the row
		try {
			mvc.perform(get("/api/v1/projects/settings").cookie(owner));
		} catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
		if (jdbc.update("UPDATE pm_settings SET auto_from_ops = TRUE, auto_project_id = ? WHERE organization_id = ?", project, org) == 0) {
			jdbc.update("INSERT INTO pm_settings (organization_id, auto_from_ops, auto_project_id) VALUES (?, TRUE, ?)", org, project);
		}
	}

	private List<String> tasks() {
		return jdbc.queryForList("SELECT title FROM pm_tasks WHERE organization_id = ? AND deleted_at IS NULL ORDER BY source_key", String.class, org);
	}

	private List<String> comments() {
		return jdbc.queryForList("SELECT body FROM pm_comments WHERE organization_id = ? ORDER BY created_at", String.class, org);
	}

	@Test
	void anExpiringCredentialBecomesOneTask() {
		StaffMember khan = provider("Khan", WED.plusDays(60), null);
		provider("Later", WED.plusDays(200), null);
		jobs.credentialTasks(at(WED, 8, 0));
		assertThat(tasks()).as("no project chosen").isEmpty();

		chooseProject();
		jobs.credentialTasks(at(WED.plusDays(1), 6, 59));
		assertThat(tasks()).as("before 7:00").isEmpty();
		jobs.credentialTasks(at(WED.plusDays(1), 7, 0));
		assertThat(tasks()).containsExactly("Credential due: License");
		jobs.credentialTasks(at(WED.plusDays(2), 7, 0));
		assertThat(tasks()).as("no second task").hasSize(1);
		assertThat(comments()).isEmpty();

		khan.setLicenseExpiresOn(WED.plusDays(800));
		khan = save(khan);
		jobs.credentialTasks(at(WED.plusDays(3), 7, 0));
		jobs.credentialTasks(at(WED.plusDays(4), 7, 0));
		assertThat(comments()).singleElement().asString().startsWith("Renewed on ").endsWith(", please close.");
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pm_tasks WHERE organization_id = ? AND completed_at IS NULL", Integer.class, org)).as("stays open").isEqualTo(1);
	}

	@Test
	void aDeletedTaskIsNotMadeAgain() {
		provider("Khan", WED.plusDays(60), null);
		chooseProject();
		jobs.credentialTasks(at(WED, 7, 0));
		jdbc.update("UPDATE pm_tasks SET deleted_at = NOW() WHERE organization_id = ?", org);
		jobs.credentialTasks(at(WED.plusDays(1), 7, 0));
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pm_tasks WHERE organization_id = ?", Integer.class, org)).isEqualTo(1);
	}

	@Test
	void joinedJobsNeedBothModules() throws Exception {
		provider("Khan", WED.plusDays(60), null);
		chooseProject();
		modules("ops");
		jobs.credentialTasks(at(WED, 7, 0));
		assertThat(tasks()).as("Projects is off").isEmpty();
		mvc.perform(get("/api/v1/automations").cookie(owner)).andExpect(status().isOk())
				.andExpect(jsonPath("$.automations[?(@.key == 'credential-tasks')]").isEmpty())
				.andExpect(jsonPath("$.automations[?(@.key == 'expired-on-schedule')]").isEmpty());
		modules("ops", "tc");
		mvc.perform(get("/api/v1/automations").cookie(owner))
				.andExpect(jsonPath("$.automations[?(@.key == 'credential-tasks')]").isEmpty())
				.andExpect(jsonPath("$.automations[?(@.key == 'expired-on-schedule')].module").value("Operations and Time Clock"));
		modules("ops", "tc", "pm", "crm", "mkt");
		mvc.perform(get("/api/v1/automations").cookie(owner)).andExpect(jsonPath("$.automations.length()").value(13))
				.andExpect(jsonPath("$.automations[?(@.key == 'credential-tasks')].hears[0]").value("OWNER Tester"));
	}

	/* ── H. Expired credential on the schedule ──────────────────────── */

	private void shift(UUID user, LocalDate day) {
		jdbc.update("INSERT INTO tc_schedule_shifts (id, organization_id, user_id, starts_at, ends_at) VALUES (?, ?, ?, ?, ?)", UUID.randomUUID(), org, user,
				Timestamp.from(at(day, 9, 0)), Timestamp.from(at(day, 17, 0)));
	}

	@Test
	void anExpiredLicenseOnTheScheduleWarnsOnceADay() {
		UUID lee = member("PROVIDER");
		StaffMember m = provider("Lee", WED.minusDays(3), lee);
		provider("NotLinked", WED.minusDays(3), null);
		jobs.expiredOnSchedule(at(WED, 9, 0));
		assertThat(subjects(ownerId)).as("no shifts").isEmpty();
		shift(lee, WED.plusDays(2));
		shift(lee, WED.plusDays(3));
		shift(lee, WED.plusDays(9));
		jobs.expiredOnSchedule(at(WED.plusDays(1), 7, 14));
		assertThat(subjects(ownerId)).as("before 7:15").isEmpty();
		jobs.expiredOnSchedule(at(WED.plusDays(1), 7, 15));
		jobs.expiredOnSchedule(at(WED.plusDays(1), 9, 0));
		assertThat(subjects(ownerId)).containsExactly("Dr. Lee is scheduled with an expired state license");
		assertThat(body(ownerId)).contains("Dr. Lee's state license expired on ").contains("They are scheduled on Friday, ").contains("; Saturday, ")
				.doesNotContain(String.valueOf(OperationsReminders.DATE.format(WED.plusDays(9))));
		assertThat(subjects(lee)).as("providers can't manage the schedule").isEmpty();
		jobs.expiredOnSchedule(at(WED.plusDays(2), 7, 20));
		assertThat(subjects(ownerId)).as("not fixed: again the next day").hasSize(2);
		clear();

		m.setLicenseExpiresOn(WED.plusDays(400));
		m = save(m);
		jobs.expiredOnSchedule(at(WED.plusDays(3), 7, 0).plusSeconds(1200));
		assertThat(subjects(ownerId)).as("fixed").isEmpty();
	}

	@Test
	void aLicenseThatRunsOutBeforeTheShiftWarnsToo() {
		UUID lee = member("PROVIDER");
		provider("Lee", WED.plusDays(3), lee);
		shift(lee, WED.plusDays(3));
		jobs.expiredOnSchedule(at(WED, 8, 0));
		assertThat(subjects(ownerId)).as("still valid on its last day").isEmpty();
		shift(lee, WED.plusDays(5));
		jobs.expiredOnSchedule(at(WED.plusDays(1), 8, 0));
		assertThat(subjects(ownerId)).containsExactly("Dr. Lee is scheduled after their state license expires");
		assertThat(body(ownerId)).contains("expires on ");
	}

	/* ── I. Time off with visits booked ─────────────────────────────── */

	private UUID away(UUID user, LocalDate from, LocalDate to, int hours, String status) {
		UUID id = UUID.randomUUID();
		jdbc.update("INSERT INTO tc_pto_requests (id, organization_id, user_id, pto_type, start_date, end_date, hours, status) VALUES (?, ?, ?, 'VACATION', ?, ?, ?, ?)",
				id, org, user, Date.valueOf(from), Date.valueOf(to), hours, status);
		return id;
	}

	private void visit(LocalDate day, String provider, UUID assigned, String status) {
		UUID patient = UUID.randomUUID();
		jdbc.update("INSERT INTO crm_patients (id, organization_id, first_name, last_name, full_name) VALUES (?, ?, 'Maria', 'Secret', 'Maria Secret')", patient, org);
		jdbc.update("""
				INSERT INTO crm_appointments (id, organization_id, patient_id, title, starts_at, provider_name, assigned_user_id, status)
				VALUES (?, ?, ?, 'Visit', ?, ?, ?, ?::crm_appointment_status)
				""", UUID.randomUUID(), org, patient, Timestamp.from(at(day, 10, 0)), provider, assigned, status);
	}

	@Test
	void visitsDuringApprovedTimeOffWarnOncePerNewVisit() {
		UUID khan = member("PROVIDER");
		provider("Khan", WED.plusDays(400), khan);
		LocalDate from = WED.plusDays(5);
		UUID request = away(khan, from, from.plusDays(2), 24, "PENDING");
		visit(from, "Dr. Khan", null, "SCHEDULED");
		visit(from.plusDays(2), " dr.  khan", null, "CONFIRMED");
		visit(from.plusDays(1), null, khan, "SCHEDULED");
		visit(from.plusDays(1), "Khan", null, "SCHEDULED");
		visit(from.plusDays(1), "Dr. Khan", null, "CANCELLED");
		visit(from.plusDays(3), "Dr. Khan", null, "SCHEDULED");
		visit(from.plusDays(1), "Dr. Other", khan, "SCHEDULED");
		jobs.visitsDuringTimeOff(at(WED, 9, 0));
		assertThat(subjects(ownerId)).as("not approved yet").isEmpty();

		jdbc.update("UPDATE tc_pto_requests SET status = 'APPROVED' WHERE id = ?", request);
		jobs.visitsDuringTimeOff(at(WED, 10, 0));
		jobs.visitsDuringTimeOff(at(WED, 11, 0));
		assertThat(subjects(ownerId)).containsExactly("3 visits are booked while Dr. Khan is away");
		assertThat(body(ownerId)).contains("3 visits are booked on those days. Move them or choose another provider.").doesNotContain("Maria", "Secret");

		visit(from, "Dr. Khan", null, "SCHEDULED");
		jobs.visitsDuringTimeOff(at(WED, 12, 0));
		assertThat(subjects(ownerId)).as("booked later: a new alert").hasSize(2).contains("4 visits are booked while Dr. Khan is away");
		clear();

		jdbc.update("UPDATE tc_pto_requests SET status = 'CANCELLED' WHERE id = ?", request);
		visit(from, "Dr. Khan", null, "SCHEDULED");
		jobs.visitsDuringTimeOff(at(WED, 13, 0));
		assertThat(subjects(ownerId)).as("time off cancelled").isEmpty();
	}

	@Test
	void partOfADayAsksToCheckTheTimes() {
		UUID khan = member("PROVIDER");
		provider("Khan", WED.plusDays(400), khan);
		away(khan, WED.plusDays(1), WED.plusDays(1), 4, "APPROVED");
		visit(WED.plusDays(1), "Dr. Khan", null, "SCHEDULED");
		jobs.visitsDuringTimeOff(at(WED, 9, 0));
		assertThat(subjects(ownerId)).containsExactly("1 visit is booked on a day Dr. Khan is partly away");
		assertThat(body(ownerId)).contains("is off for 4 hours on ").contains("Check if the times overlap.");
	}

	@Test
	void timeOffNeedsBothModules() {
		UUID khan = member("PROVIDER");
		provider("Khan", WED.plusDays(400), khan);
		away(khan, WED.plusDays(1), WED.plusDays(1), 8, "APPROVED");
		visit(WED.plusDays(1), "Dr. Khan", null, "SCHEDULED");
		modules("tc");
		jobs.visitsDuringTimeOff(at(WED, 9, 0));
		assertThat(subjects(ownerId)).isEmpty();
		modules("tc", "crm");
		jobs.visitsDuringTimeOff(at(WED, 10, 0));
		assertThat(subjects(ownerId)).containsExactly("1 visit is booked while Dr. Khan is away");
	}

	/* ── Booked visits not in network ───────────────────────────────── */

	private UUID aetna() {
		UUID id = UUID.randomUUID();
		jdbc.update("INSERT INTO ops_payers (id, organization_id, name, short_name, payer_type, active) VALUES (?, ?, 'Aetna', 'Aetna', 'Commercial', TRUE)", id, org);
		return id;
	}

	private void enroll(StaffMember who, UUID payer, String status, UUID assigned) {
		jdbc.update("DELETE FROM ops_payer_enrollments WHERE organization_id = ? AND staff_id = ?", org, who.getId());
		jdbc.update("INSERT INTO ops_payer_enrollments (id, organization_id, staff_id, payer_id, status, effective_on, owner_user_id) VALUES (?, ?, ?, ?, ?, DATE '2020-01-01', ?)",
				UUID.randomUUID(), org, who.getId(), payer, status, assigned);
	}

	private UUID visit(StaffMember who, String insurance, LocalDate day) {
		UUID patient = UUID.randomUUID();
		jdbc.update("INSERT INTO crm_patients (id, organization_id, first_name, last_name, full_name, insurance_payer) VALUES (?, ?, 'Secret', 'Patient', 'Secret Patient', ?)", patient, org, insurance);
		UUID id = UUID.randomUUID();
		jdbc.update("INSERT INTO crm_appointments (id, organization_id, patient_id, title, provider_id, starts_at) VALUES (?, ?, ?, 'Visit', ?, ?)",
				id, org, patient, who.getId(), Timestamp.from(at(day, 10, 0)));
		return id;
	}

	private List<String> alerts(UUID user) {
		return jdbc.queryForList("SELECT title FROM automation_alerts WHERE organization_id = ? AND user_id = ? ORDER BY created_at, id", String.class, org, user);
	}

	@Test
	void oneDenialSendsOneMessage() {
		StaffMember khan = provider("Khan", null, null);
		UUID payer = aetna();
		enroll(khan, payer, "In process", null);
		visit(khan, "Aetna", WED.plusDays(3));
		visit(khan, "aetna", WED.plusDays(2));
		visit(khan, "Aetna", WED.minusDays(1)); // over
		visit(khan, null, WED.plusDays(1));
		jdbc.update("UPDATE crm_appointments SET status = 'CANCELLED' WHERE id = ?", visit(khan, "Aetna", WED.plusDays(1)));
		UUID sample = visit(khan, "Aetna", WED.plusDays(1));
		jdbc.update("INSERT INTO crm_sample_records (organization_id, entity_type, entity_id) VALUES (?, 'APPOINTMENT', ?)", org, sample);
		jobs.visitsNotInNetwork(at(WED, 9, 0));
		assertThat(subjects(ownerId)).as("not denied").isEmpty();

		enroll(khan, payer, "Denied", null);
		jobs.visitsNotInNetwork(at(WED, 9, 10));
		jobs.visitsNotInNetwork(at(WED, 9, 20));
		assertThat(subjects(ownerId)).containsExactly("2 booked visits are affected: Dr. Khan is not in network with Aetna");
		assertThat(alerts(ownerId)).hasSize(1);
		assertThat(body(ownerId)).contains("the first on").doesNotContain("Secret");
		assertThat(jdbc.queryForObject("SELECT link FROM automation_alerts WHERE organization_id = ?", String.class, org))
				.isEqualTo("/app/crm/appointments?billing=RED&from=" + WED.plusDays(2));

		clear();
		enroll(khan, payer, "Approved", null);
		jobs.visitsNotInNetwork(at(WED, 10, 0));
		assertThat(subjects(ownerId)).as("good news needs no message").isEmpty();
		enroll(khan, payer, "Terminated", null);
		jobs.visitsNotInNetwork(at(WED, 11, 0));
		assertThat(subjects(ownerId)).as("ended later is news").hasSize(1);
	}

	@Test
	void severalChangesAreOneMessageAndTheAssignedPersonHears() {
		StaffMember khan = provider("Khan", null, null);
		StaffMember reed = provider("Reed", null, null);
		UUID admin = member("ADMIN");
		UUID front = member("FRONT");
		UUID payer = aetna();
		enroll(khan, payer, "Denied", admin);
		enroll(reed, payer, "Terminated", admin);
		visit(khan, "Aetna", WED.plusDays(3));
		visit(reed, "Aetna", WED.plusDays(2));
		jobs.visitsNotInNetwork(at(WED, 9, 0));
		assertThat(subjects(admin)).containsExactly("2 booked visits are with a provider who is not in network");
		assertThat(subjects(ownerId)).isEmpty();

		// Assigned to someone who may not open credentialing: the owner hears
		clear();
		jdbc.update("DELETE FROM automation_marks WHERE organization_id = ?", org);
		jdbc.update("UPDATE ops_payer_enrollments SET owner_user_id = ? WHERE organization_id = ?", front, org);
		jobs.visitsNotInNetwork(at(WED, 10, 0));
		assertThat(subjects(front)).isEmpty();
		assertThat(subjects(ownerId)).hasSize(1);
	}

	@Test
	void notInNetworkNeedsBothModulesAndTheSwitch() {
		StaffMember khan = provider("Khan", null, null);
		enroll(khan, aetna(), "Denied", null);
		visit(khan, "Aetna", WED.plusDays(3));
		modules("ops");
		jobs.visitsNotInNetwork(at(WED, 9, 0));
		modules("crm");
		jobs.visitsNotInNetwork(at(WED, 9, 10));
		modules("ops", "crm");
		jdbc.update("INSERT INTO automation_settings (organization_id, automation_key, enabled) VALUES (?, 'visits-not-in-network', FALSE)", org);
		jobs.visitsNotInNetwork(at(WED, 9, 20));
		assertThat(subjects(ownerId)).isEmpty();
		jdbc.update("UPDATE automation_settings SET enabled = TRUE WHERE organization_id = ? AND automation_key = 'visits-not-in-network'", org);
		jobs.visitsNotInNetwork(at(WED, 9, 30));
		assertThat(subjects(ownerId)).hasSize(1);
	}
}
