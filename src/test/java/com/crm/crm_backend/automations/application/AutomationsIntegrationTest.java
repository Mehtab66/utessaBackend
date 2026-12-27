package com.crm.crm_backend.automations.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.crm.application.RingCentralService;
import com.crm.crm_backend.crm.domain.Appointment;
import com.crm.crm_backend.crm.domain.AppointmentStatus;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.domain.PhoneMessage;
import com.crm.crm_backend.crm.domain.Recall;
import com.crm.crm_backend.crm.infrastructure.AppointmentRepository;
import com.crm.crm_backend.crm.infrastructure.MessageRepository;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.crm.infrastructure.RecallRepository;
import com.crm.crm_backend.marketing.application.KeywordService;
import com.crm.crm_backend.operations.domain.EmploymentStatus;
import com.crm.crm_backend.operations.domain.InventoryItem;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.domain.Vendor;
import com.crm.crm_backend.operations.domain.VendorBaaStatus;
import com.crm.crm_backend.operations.infrastructure.InventoryItemRepository;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.operations.infrastructure.VendorRepository;
import com.crm.crm_backend.shared.tenant.TenantContext;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.servlet.http.Cookie;

/** The cases of the plan for jobs A to F and the Automations page. */
@AutoConfigureMockMvc
class AutomationsIntegrationTest extends BillingIntegrationTestBase {

	private static final ZoneId ZONE = ZoneId.of("America/New_York");
	/** A Wednesday, far enough from both clock changes. */
	private static final LocalDate WED = LocalDate.now().plusMonths(1).with(TemporalAdjusters.next(DayOfWeek.WEDNESDAY));

	@MockitoBean
	JavaMailSender mail;
	@MockitoBean
	RingCentralService ringCentral;
	@Autowired
	OperationsReminders operations;
	@Autowired
	RecallAlerts recalls;
	@Autowired
	VisitReminders reminders;
	@Autowired
	AutomationMessages messages;
	@Autowired
	NightlyCleanUp cleanUp;
	@Autowired
	KeywordService keywords;
	@Autowired
	StaffMemberRepository staff;
	@Autowired
	VendorRepository vendors;
	@Autowired
	InventoryItemRepository supplies;
	@Autowired
	PatientRepository patients;
	@Autowired
	AppointmentRepository appointments;
	@Autowired
	RecallRepository recallRows;
	@Autowired
	MessageRepository texts;
	@Autowired
	com.crm.crm_backend.billing.application.EntitlementService entitlements;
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
		ownerId = lastMember("OWNER");
		// Only this test's practice runs
		for (Automation a : Automation.values()) {
			jdbc.update("""
					INSERT INTO automation_settings (organization_id, automation_key, enabled) SELECT id, ?, FALSE FROM organizations WHERE id <> ?
					ON CONFLICT (organization_id, automation_key) DO UPDATE SET enabled = FALSE WHERE automation_settings.enabled IS DISTINCT FROM FALSE
					""", a.key(), org);
		}
		jdbc.update("UPDATE automation_emails SET status = 'DROPPED' WHERE status = 'QUEUED'");
		when(mail.createMimeMessage()).thenAnswer(i -> new MimeMessage(Session.getInstance(new Properties())));
		when(ringCentral.canText(any())).thenReturn(true);
		answer("SENT");
	}

	private void answer(String status) {
		doAnswer(i -> {
			PhoneMessage m = i.getArgument(0);
			m.setStatus(status);
			texts.save(m);
			return null;
		}).when(ringCentral).deliver(any(), any());
	}

	private UUID lastMember(String role) {
		return jdbc.queryForObject("SELECT user_id FROM memberships WHERE organization_id = ? AND role::text = ? ORDER BY created_at DESC LIMIT 1", UUID.class, org, role);
	}

	private UUID member(String role) {
		memberSession(org, role);
		return lastMember(role);
	}

	private static Instant at(LocalDate day, int hour, int minute) {
		return day.atTime(hour, minute).atZone(ZONE).toInstant();
	}

	private <T> T save(org.springframework.data.jpa.repository.JpaRepository<T, UUID> repo, T row) {
		return TenantContext.callAs(org, () -> repo.saveAndFlush(row));
	}

	private List<Map<String, Object>> emails() {
		return jdbc.queryForList("SELECT * FROM automation_emails WHERE organization_id = ? ORDER BY created_at, id", org);
	}

	private List<String> subjects(UUID user) {
		return jdbc.queryForList("SELECT subject FROM automation_emails WHERE organization_id = ? AND user_id = ? ORDER BY created_at, id", String.class, org, user);
	}

	private List<String> alerts(UUID user) {
		return jdbc.queryForList("SELECT title FROM automation_alerts WHERE organization_id = ? AND user_id = ? AND read_at IS NULL ORDER BY created_at, id", String.class, org, user);
	}

	private void clear() {
		jdbc.update("DELETE FROM automation_emails WHERE organization_id = ?", org);
		jdbc.update("DELETE FROM automation_alerts WHERE organization_id = ?", org);
	}

	/* ── A. Credentials ─────────────────────────────────────────────── */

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
		m.setNpi("1");
		m.setCaqhId("1");
		m.setCaqhAttestedOn(WED.minusDays(10));
		m.setUserId(login);
		return save(staff, m);
	}

	@Test
	void caqhRemindsFrom30DaysAndChecksAreListedOnceAWeek() {
		UUID doctor = member("PROVIDER");
		StaffMember m = provider("Nair", null, doctor);
		m.setLicenseNumber(null);
		m.setCaqhAttestedOn(WED.minusDays(60));
		m = save(staff, m);
		operations.credentials(at(WED, 7, 0));
		assertThat(subjects(doctor)).isEmpty();
		m.setCaqhAttestedOn(WED.minusDays(106));
		save(staff, m);
		operations.credentials(at(WED.plusDays(1), 7, 0));
		assertThat(subjects(doctor)).containsExactly("Your CAQH attestation is due in 13 days");
		clear();
		jdbc.update("INSERT INTO ops_check_findings (id, organization_id, staff_id, source, finding_key, title) VALUES (?, ?, ?, 'OIG', 'k', 'Possible match on the OIG exclusion list')",
				UUID.randomUUID(), org, m.getId());
		operations.officialChecks(at(WED, 7, 0));
		operations.officialChecks(at(WED.plusDays(1), 7, 0));
		assertThat(subjects(ownerId)).hasSize(1).first().asString().startsWith("1 check to review at ");
	}

	@Test
	void credentialsRemindOnTheirDaysOnce() {
		UUID doctor = member("PROVIDER");
		UUID front = member("FRONT");
		StaffMember khan = provider("Khan", WED.plusDays(31), doctor);
		StaffMember gone = provider("Gone", WED.plusDays(30), null);
		gone.setStatus(EmploymentStatus.INACTIVE);
		save(staff, gone);
		provider("NoLogin", WED.plusDays(200), null);

		operations.credentials(at(WED, 6, 59));
		assertThat(emails()).as("before 7:00").isEmpty();
		operations.credentials(at(WED, 7, 0));
		assertThat(subjects(doctor)).as("31 days: caught up as the 60-day reminder").containsExactly("Your state license expires in 31 days");
		clear();
		operations.credentials(at(WED.plusDays(1), 7, 5));
		operations.credentials(at(WED.plusDays(1), 7, 15));
		assertThat(subjects(doctor)).containsExactly("Your state license expires in 30 days");
		assertThat(alerts(doctor)).containsExactly("Your state license expires in 30 days");
		assertThat(subjects(ownerId)).hasSize(1).first().asString().startsWith("1 credential needs attention at IT Practice");
		assertThat((String) emails().stream().filter(e -> ownerId.equals(e.get("user_id"))).findFirst().orElseThrow().get("body"))
				.contains("Expiring soon:\n• Dr. Khan: State license, ").contains("(30 days)").doesNotContain("Gone");
		assertThat(subjects(front)).isEmpty();
		clear();
		operations.credentials(at(WED.plusDays(2), 9, 0));
		assertThat(emails()).as("29 days is no reminder day").isEmpty();

		// Renewed: quiet, and the countdown starts again for the new date
		khan.setLicenseExpiresOn(WED.plusDays(400));
		khan = save(staff, khan);
		operations.credentials(at(WED.plusDays(18), 9, 0));
		assertThat(emails()).isEmpty();
		// Expired: on the day, then once a week
		khan.setLicenseExpiresOn(WED.plusDays(20));
		save(staff, khan);
		for (int d = 20; d <= 34; d++) {
			operations.credentials(at(WED.plusDays(d), 7, 0));
		}
		assertThat(subjects(doctor)).containsExactly("Your state license expires today", "Your state license has expired", "Your state license has expired");
	}

	@Test
	void managersGetOneEmailWithEverythingAndMissingDatesOnMonday() {
		UUID hr = member("HR");
		for (int i = 0; i < 10; i++) {
			provider("P" + i, WED.minusDays(3), null);
		}
		provider("Undated", null, null);
		operations.credentials(at(WED, 8, 0));
		assertThat(subjects(hr)).hasSize(1).first().asString().startsWith("10 credentials need attention");
		clear();
		operations.credentials(at(WED.with(TemporalAdjusters.next(DayOfWeek.MONDAY)), 8, 0));
		assertThat((String) emails().get(0).get("body")).contains("Date missing:\n• Dr. Undated: State license expiration date not set").as("a week later").contains("Expired:\n• Dr. P0");
	}

	@Test
	void practicesWithoutTheModuleOrWithItOffHearNothing() {
		provider("Khan", WED.plusDays(30), null);
		jdbc.update("DELETE FROM organization_services WHERE organization_id = ? AND service = 'ops'", org);
		operations.credentials(at(WED, 8, 0));
		assertThat(emails()).as("module off").isEmpty();
		jdbc.update("INSERT INTO organization_services VALUES (?, 'ops')", org);
		jdbc.update("INSERT INTO automation_settings (organization_id, automation_key, enabled) VALUES (?, 'credentials', FALSE)", org);
		operations.credentials(at(WED, 8, 0));
		assertThat(emails()).as("automation off").isEmpty();
		jdbc.update("UPDATE automation_settings SET enabled = TRUE WHERE organization_id = ? AND automation_key = 'credentials'", org);
		jdbc.update("UPDATE organizations SET trial_ends_at = NOW() - INTERVAL '1 day' WHERE id = ?", org);
		entitlements.evict(org);
		operations.credentials(at(WED, 8, 0));
		assertThat(emails()).as("trial over").isEmpty();
	}

	/* ── Payer applications ─────────────────────────────────────────── */

	private UUID enrollment(StaffMember m, String payer, Integer usualDays, String status, LocalDate sent, LocalDate followUp, UUID assigned) {
		UUID payerId = UUID.randomUUID();
		jdbc.update("INSERT INTO ops_payers (id, organization_id, name, short_name, typical_days) VALUES (?, ?, ?, ?, ?)", payerId, org, payer, payer, usualDays);
		UUID id = UUID.randomUUID();
		jdbc.update("INSERT INTO ops_payer_enrollments (id, organization_id, staff_id, payer_id, status, submitted_on, follow_up_on, owner_user_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
				id, org, m.getId(), payerId, status, sent, followUp, assigned);
		return id;
	}

	private String payerBody(UUID user) {
		return jdbc.queryForObject("SELECT body FROM automation_emails WHERE organization_id = ? AND user_id = ? AND automation_key = 'payer-follow-ups'", String.class, org, user);
	}

	@Test
	void payerProblemsGoToTheAssignedPersonAndTheRestToManagers() {
		UUID hr = member("HR");
		UUID front = member("FRONT");
		StaffMember khan = provider("Khan", WED.plusDays(300), null);
		UUID late = enrollment(khan, "Aetna", 75, "In process", WED.minusDays(20), WED.minusDays(1), hr);
		enrollment(khan, "Cigna", 60, "Denied", null, null, null);
		enrollment(khan, "UHC", 90, "Application submitted", WED.minusDays(100), null, front);
		enrollment(khan, "BCBS", 90, "Application submitted", WED.minusDays(90), null, null);
		enrollment(khan, "Humana", 60, "In process", WED.minusDays(200), WED.plusDays(3), null);
		enrollment(khan, "Molina", 60, "Approved", WED.minusDays(200), WED.minusDays(3), null);
		StaffMember gone = provider("Gone", null, null);
		gone.setStatus(EmploymentStatus.INACTIVE);
		save(staff, gone);
		enrollment(gone, "Tricare", 45, "Denied", null, null, null);

		operations.payers(at(WED, 6, 59));
		assertThat(emails()).as("before 7:00").isEmpty();
		operations.payers(at(WED, 7, 0));
		assertThat(subjects(front)).as("can't open credentialing any more").isEmpty();
		assertThat(subjects(hr)).containsExactly("3 payer applications need action at " + jdbc.queryForObject("SELECT name FROM organizations WHERE id = ?", String.class, org));
		assertThat(payerBody(hr)).contains("Follow-up is late:\n• Dr. Khan, Aetna, was due ").contains("Denied:\n• Dr. Khan, Cigna\n");
		assertThat(payerBody(ownerId)).contains("Cigna").contains("UHC, sent ").contains("(100 days, usually 90 days)")
				.doesNotContain("Aetna").doesNotContain("BCBS").doesNotContain("Humana").doesNotContain("Molina").doesNotContain("Gone");
		clear();

		// Quiet the next day, then again after a week
		operations.payers(at(WED.plusDays(1), 7, 0));
		assertThat(emails()).as("BCBS is now one day over its 90 days").hasSize(2).allSatisfy(e -> assertThat((String) e.get("body")).contains("BCBS").doesNotContain("Cigna"));
		clear();
		jdbc.update("UPDATE automation_marks SET created_at = created_at - INTERVAL '7 days' WHERE organization_id = ?", org);
		operations.payers(at(WED.plusDays(2), 7, 0));
		assertThat(payerBody(hr)).contains("Aetna").contains("Cigna");
		clear();

		// A new follow-up day makes it quiet, and passing that day is news again
		jdbc.update("UPDATE ops_payer_enrollments SET follow_up_on = ? WHERE id = ?", WED.plusDays(3), late);
		operations.payers(at(WED.plusDays(3), 7, 0));
		assertThat(emails()).isEmpty();
		operations.payers(at(WED.plusDays(4), 7, 0));
		assertThat(payerBody(hr)).contains("Aetna");
	}

	/* ── B and C ────────────────────────────────────────────────────── */

	private Vendor vendor(String name, LocalDate ends, VendorBaaStatus baa) {
		Vendor v = new Vendor();
		v.setOrganizationId(org);
		v.setName(name);
		v.setCategory("Other");
		v.setContractEnd(ends);
		v.setBaaStatus(baa);
		return save(vendors, v);
	}

	@Test
	void vendorsWarnBeforeTheEndAndWeeklyAboutBaas() {
		vendor("Labs", WED.plusDays(30), VendorBaaStatus.SIGNED);
		vendor("Shredder", null, VendorBaaStatus.PENDING);
		Vendor old = vendor("Old", WED.plusDays(7), VendorBaaStatus.PENDING);
		old.setActive(false);
		save(vendors, old);
		operations.vendors(at(WED, 7, 0));
		operations.vendors(at(WED.plusDays(1), 7, 0));
		assertThat(subjects(ownerId)).containsExactlyInAnyOrder("Contract with Labs ends in 30 days", "BAA not signed: 1 vendor");
		clear();
		jdbc.update("UPDATE automation_marks SET created_at = created_at - INTERVAL '7 days' WHERE organization_id = ? AND mark = 'baa'", org);
		operations.vendors(at(WED.plusDays(23), 7, 0));
		assertThat(subjects(ownerId)).containsExactlyInAnyOrder("Contract with Labs ends in 7 days", "BAA not signed: 1 vendor");
	}

	@Test
	void suppliesAreListedOnceUntilRestockedOrAWeekLater() {
		UUID front = member("FRONT");
		InventoryItem gloves = new InventoryItem();
		gloves.setOrganizationId(org);
		gloves.setName("Gloves");
		gloves.setQty(4);
		gloves.setReorderLevel(10);
		gloves = save(supplies, gloves);
		InventoryItem lidocaine = new InventoryItem();
		lidocaine.setOrganizationId(org);
		lidocaine.setName("Lidocaine");
		lidocaine.setQty(5);
		lidocaine.setExpiresOn(WED.minusDays(1));
		save(supplies, lidocaine);
		operations.supplies(at(WED, 7, 0));
		assertThat(subjects(ownerId)).containsExactly("2 supplies need attention");
		assertThat((String) emails().get(0).get("body")).contains("Expired: do not use:\n• Lidocaine").contains("• Gloves: 4 left, reorder at 10");
		assertThat(subjects(front)).as("can open the inventory, but is not in charge").isEmpty();
		clear();
		operations.supplies(at(WED.plusDays(1), 7, 0));
		assertThat(emails()).isEmpty();
		gloves.setQty(50);
		gloves = save(supplies, gloves);
		operations.supplies(at(WED.plusDays(2), 7, 0));
		gloves.setQty(2);
		save(supplies, gloves);
		operations.supplies(at(WED.plusDays(3), 7, 0));
		assertThat(subjects(ownerId)).containsExactly("1 supply needs attention");
	}

	/* ── D. Recalls ─────────────────────────────────────────────────── */

	private Patient patient(Consumer<Patient> change) {
		Patient p = new Patient();
		p.setOrganizationId(org);
		p.setFirstName("Maria");
		p.setLastName("Lopez");
		p.setFullName("Maria Lopez");
		String phone = "555" + String.valueOf(Math.abs(UUID.randomUUID().getMostSignificantBits())).substring(0, 7);
		p.setPhone(phone);
		p.setPhoneNormalized(phone);
		p.setEmail("maria-" + UUID.randomUUID() + "@example.test");
		p.setConsentSms(true);
		p.setState("NY");
		change.accept(p);
		return save(patients, p);
	}

	private void recall(Patient p, LocalDate next, Recall.Status status) {
		Recall r = new Recall();
		r.setOrganizationId(org);
		r.setPatientId(p.getId());
		r.setMissedAt(Instant.now());
		r.setMissType("NO_SHOW");
		r.setStatus(status);
		r.setNextAttemptOn(next);
		save(recallRows, r);
	}

	@Test
	void recallsCountOnlyWhoToCallToday() {
		UUID front = member("FRONT");
		UUID billing = member("BILLING");
		recall(patient(p -> { }), WED, Recall.Status.TO_CALL);
		recall(patient(p -> { }), WED.minusDays(1), Recall.Status.NOT_REACHED);
		recall(patient(p -> { }), WED.plusDays(1), Recall.Status.NOT_REACHED);
		recall(patient(p -> { }), WED, Recall.Status.CLOSED);
		Patient booked = patient(p -> { });
		recall(booked, WED, Recall.Status.TO_CALL);
		visit(booked, at(WED.plusDays(9), 10, 0));
		recalls.run(at(WED, 8, 0));
		assertThat(alerts(front)).containsExactly("2 patients to call back today");
		assertThat(alerts(billing)).isEmpty();
		assertThat(jdbc.queryForObject("SELECT body FROM automation_alerts WHERE organization_id = ? AND user_id = ?", String.class, org, front))
				.startsWith("1 is waiting since yesterday or earlier.");
		recalls.run(at(WED.plusDays(1), 8, 0));
		assertThat(alerts(front)).as("yesterday's message is replaced").containsExactly("3 patients to call back today");
		recalls.run(at(WED.plusDays(3), 8, 0));
		assertThat(alerts(front)).as("Saturday").containsExactly("3 patients to call back today");
		assertThat(emails()).isEmpty();
	}

	/* ── E. Visit reminders ─────────────────────────────────────────── */

	private Appointment visit(Patient p, Instant start) {
		Appointment a = new Appointment();
		a.setOrganizationId(org);
		a.setPatientId(p.getId());
		a.setTitle("Cardiology consult");
		a.setStartsAt(start);
		return save(appointments, a);
	}

	private void remindersOn() throws Exception {
		mvc.perform(json(put("/api/v1/automations/practice"), "{\"timeZone\":\"America/New_York\",\"phone\":\"(555) 010-2000\",\"address\":\"1 Main St\"}")).andExpect(status().isOk());
		mvc.perform(json(put("/api/v1/automations/visit-reminders"), "{\"enabled\":true}")).andExpect(status().isOk());
	}

	private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder r, String body) {
		return r.cookie(owner).contentType(MediaType.APPLICATION_JSON).content(body);
	}

	private List<String> sentTexts(Patient p) {
		return jdbc.queryForList("SELECT body FROM crm_messages WHERE patient_id = ? AND direction = 'OUT' ORDER BY created_at", String.class, p.getId());
	}

	private String note(Appointment a) {
		return jdbc.queryForObject("SELECT reminder_note FROM crm_appointments WHERE id = ?", String.class, a.getId());
	}

	@Test
	void patientsGetTwoTextsAndNeverTheReason() throws Exception {
		Patient p = patient(x -> { });
		Appointment a = visit(p, at(WED, 10, 30));
		reminders.run(at(WED.minusDays(2), 11, 0));
		assertThat(sentTexts(p)).as("off until the practice turns it on").isEmpty();
		remindersOn();
		for (int h = 8; h <= 20; h++) {
			reminders.run(at(WED.minusDays(2), h, 0));
			reminders.run(at(WED.minusDays(1), h, 0));
		}
		String practice = jdbc.queryForObject("SELECT name FROM organizations WHERE id = ?", String.class, org);
		String day = java.time.format.DateTimeFormatter.ofPattern("EEE, MMM d", java.util.Locale.US).format(WED);
		assertThat(sentTexts(p)).containsExactly(practice + ": Hi Maria, you have a visit on " + day + " at 10:30 AM. To change it, call (555) 010-2000. Reply STOP to opt out.");
		assertThat(note(a)).isEqualTo("Reminder text sent");
		reminders.run(at(WED, 8, 15));
		reminders.run(at(WED, 8, 30));
		reminders.run(at(WED, 8, 45));
		assertThat(sentTexts(p)).hasSize(2).last().isEqualTo(practice + ": Reminder, your visit is today at 10:30 AM. Need help? Call (555) 010-2000. Reply STOP to opt out.");
		assertThat(String.join(" ", sentTexts(p))).doesNotContain("Cardiology");

		// Moved: new reminders follow the new time
		a = appointments.findById(a.getId()).orElseThrow();
		a.setStartsAt(at(WED.plusDays(7), 10, 30));
		save(appointments, a);
		reminders.run(at(WED.plusDays(5), 10, 45));
		assertThat(sentTexts(p)).hasSize(3);
	}

	@Test
	void whoGetsNoTextAndWhy() throws Exception {
		remindersOn();
		Appointment none = visit(patient(p -> p.setConsentSms(false)), at(WED, 10, 0));
		Appointment never = visit(patient(p -> p.setDoNotContact(true)), at(WED, 10, 0));
		Patient stopped = patient(p -> p.setConsentEmail(true));
		Appointment stop = visit(stopped, at(WED, 10, 0));
		jdbc.update("INSERT INTO mkt_suppressions (id, organization_id, channel, contact, scope, reason, source, created_at) VALUES (?, ?, 'SMS', ?, 'ALL', 'Replied STOP', 'SMS_KEYWORD', NOW())",
				UUID.randomUUID(), org, stopped.getPhoneNormalized());
		Patient emailOnly = patient(p -> {
			p.setConsentSms(false);
			p.setConsentEmail(true);
		});
		Appointment byEmail = visit(emailOnly, at(WED, 10, 0));
		Patient sample = patient(p -> { });
		visit(sample, at(WED, 10, 0));
		jdbc.update("INSERT INTO crm_sample_records (organization_id, entity_type, entity_id) VALUES (?, 'PATIENT', ?)", org, sample.getId());
		Patient cancelled = patient(p -> { });
		Appointment off = visit(cancelled, at(WED, 10, 0));
		off.setStatus(AppointmentStatus.CANCELLED);
		save(appointments, off);
		Patient twice = patient(p -> { });
		visit(twice, at(WED, 15, 0));
		visit(twice, at(WED, 9, 0));

		for (int h = 8; h <= 20; h++) {
			reminders.run(at(WED.minusDays(2), h, 0));
		}
		assertThat(note(none)).isEqualTo("No reminder: no consent");
		assertThat(note(never)).isEqualTo("No reminder: do not contact");
		assertThat(note(stop)).isEqualTo("No reminder: opted out of texts");
		verify(ringCentral, times(1)).deliver(any(), any());
		assertThat(sentTexts(twice)).singleElement().asString().contains("9:00 AM");
		assertThat(emails()).singleElement().satisfies(e -> {
			assertThat((String) e.get("to_email")).isEqualTo(emailOnly.getEmail());
			assertThat((String) e.get("body")).contains("at 10:00 AM\n1 Main St\n").doesNotContain("Cardiology");
			assertThat(e.get("link")).isNull();
		});
		messages.sendWaiting();
		assertThat(note(byEmail)).isEqualTo("Reminder email sent");
		assertThat(emails().get(0)).containsEntry("status", "SENT").containsEntry("body", null);
	}

	@Test
	void aRefusedNumberIsNotTriedAgainAndAnUnclearAnswerIsNotRepeated() throws Exception {
		remindersOn();
		Patient p = patient(x -> { });
		Appointment a = visit(p, at(WED, 10, 0));
		answer("FAILED");
		reminders.run(at(WED.minusDays(2), 10, 0));
		reminders.run(at(WED, 8, 30));
		verify(ringCentral, times(1)).deliver(any(), any());
		assertThat(note(a)).isEqualTo("Reminder text failed: check the mobile number");
		Patient q = patient(x -> { });
		Appointment b = visit(q, at(WED.plusDays(1), 10, 0));
		answer("QUEUED");
		reminders.run(at(WED.minusDays(1), 10, 0));
		reminders.run(at(WED.minusDays(1), 10, 15));
		verify(ringCentral, times(2)).deliver(any(), any());
		assertThat(note(b)).isEqualTo("Reminder text not confirmed by RingCentral");
	}

	@Test
	void withoutATextLineNothingIsLostWhileThereIsTime() throws Exception {
		remindersOn();
		Patient p = patient(x -> { });
		visit(p, at(WED, 10, 0));
		when(ringCentral.canText(any())).thenReturn(false);
		reminders.run(at(WED.minusDays(2), 10, 0));
		verify(ringCentral, never()).deliver(any(), any());
		mvc.perform(get("/api/v1/automations").cookie(owner)).andExpect(jsonPath("$.canText").value(false));
		when(ringCentral.canText(any())).thenReturn(true);
		reminders.run(at(WED.minusDays(2), 12, 0));
		assertThat(sentTexts(p)).hasSize(1);
	}

	@Test
	void theRightReminderAtTheRightHour() {
		Instant start = at(WED, 10, 30);
		assertThat(due(at(WED.minusDays(2), 10, 15), start)).isNull();
		assertThat(due(at(WED.minusDays(2), 10, 30), start)).isEqualTo(VisitReminders.Kind.TWO_DAYS);
		assertThat(due(at(WED.minusDays(1), 12, 0), start)).as("booked for tomorrow").isNull();
		assertThat(due(at(WED, 8, 30), start)).isEqualTo(VisitReminders.Kind.TWO_HOURS);
		assertThat(due(at(WED, 9, 30), start)).as("booked for 1 hour from now").isNull();
		// 8:00 visit: 6:00 is at night, so the evening before
		Instant early = at(WED, 8, 0);
		assertThat(due(at(WED.minusDays(1), 17, 45), early)).isNull();
		assertThat(due(at(WED.minusDays(1), 18, 0), early)).isEqualTo(VisitReminders.Kind.TWO_HOURS);
		assertThat(due(at(WED.minusDays(1), 21, 0), early)).as("quiet hours").isNull();
		// The patient lives in California: 10:30 in New York is 7:30 there
		assertThat(VisitReminders.due(at(WED, 8, 30), start, ZONE, ZoneId.of("America/Los_Angeles"), 8, 21)).isNull();
	}

	private static VisitReminders.Kind due(Instant now, Instant start) {
		return VisitReminders.due(now, start, ZONE, ZONE, 8, 21);
	}

	@Test
	void cancelStopsTextsAndAsksStaffToCall() {
		Patient p = patient(x -> { });
		visit(p, Instant.now().plusSeconds(86400));
		Patient noVisit = patient(x -> { });
		for (Patient x : List.of(p, noVisit)) {
			PhoneMessage m = new PhoneMessage();
			m.setOrganizationId(org);
			m.setPatientId(x.getId());
			m.setPhone(x.getPhone());
			m.setPhoneNormalized(x.getPhoneNormalized());
			m.setDirection("IN");
			m.setBody("Cancel.");
			m.setStatus("RECEIVED");
			save(texts, m);
		}
		keywords.processInbound();
		assertThat(jdbc.queryForList("SELECT title FROM crm_tasks WHERE organization_id = ?", String.class, org))
				.containsExactly("Maria Lopez replied CANCEL before a visit, please call");
		assertThat(patients.findById(p.getId()).orElseThrow().isConsentSms()).isFalse();
	}

	/* ── F, email queue and the page ────────────────────────────────── */

	@Test
	void theCleanUpRemovesOnlyWhatIsOld() {
		for (int days : new int[] { 1, 100 }) {
			jdbc.update("INSERT INTO password_reset_tokens (id, user_id, token_hash, expires_at) VALUES (?, ?, ?, NOW() - make_interval(days => ?))",
					UUID.randomUUID(), ownerId, UUID.randomUUID().toString(), days);
			jdbc.update("INSERT INTO user_sessions (id, user_id, expires_at, ended_at) VALUES (?, ?, NOW() + INTERVAL '1 day', NOW() - make_interval(days => ?))",
					UUID.randomUUID(), ownerId, days);
		}
		cleanUp.run();
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM password_reset_tokens WHERE user_id = ?", Integer.class, ownerId)).isEqualTo(1);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_sessions WHERE user_id = ?", Integer.class, ownerId)).isEqualTo(1);
	}

	@Test
	void anEmailGetsThreeTriesAndIsDroppedWhenTurnedOff() throws Exception {
		vendor("Shredder", null, VendorBaaStatus.PENDING);
		operations.vendors(at(WED, 7, 0));
		doThrow(new MailSendException("down")).when(mail).send(any(MimeMessage.class));
		for (int i = 0; i < 5; i++) {
			messages.sendWaiting();
			messages.sendWaiting();
			jdbc.update("UPDATE automation_emails SET next_try_at = NOW() WHERE organization_id = ?", org);
		}
		verify(mail, times(3)).send(any(MimeMessage.class));
		assertThat(emails()).singleElement().satisfies(e -> assertThat(e).containsEntry("status", "FAILED").containsEntry("body", null));
		doNothing().when(mail).send(any(MimeMessage.class));
		clear();
		vendor("Labs", WED.plusDays(31), VendorBaaStatus.SIGNED);
		operations.vendors(at(WED.plusDays(1), 7, 0));
		mvc.perform(json(put("/api/v1/automations/vendors"), "{\"enabled\":false}")).andExpect(status().isOk());
		messages.sendWaiting();
		assertThat(emails()).singleElement().satisfies(e -> assertThat(e).containsEntry("status", "DROPPED"));
		verify(mail, times(3)).send(any(MimeMessage.class));
	}

	@Test
	void thePageIsForOwnersAndAdminsAndKeepsPeopleAndWordingSafe() throws Exception {
		Cookie front = memberSession(org, "FRONT");
		UUID frontId = lastMember("FRONT");
		UUID hr = member("HR");
		mvc.perform(get("/api/v1/automations").cookie(front)).andExpect(status().isForbidden());
		mvc.perform(put("/api/v1/automations/vendors").cookie(front).contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}")).andExpect(status().isForbidden());
		mvc.perform(get("/api/v1/automations").cookie(owner)).andExpect(status().isOk()).andExpect(jsonPath("$.automations.length()").value(13))
				.andExpect(jsonPath("$.timeZoneChosen").value(false)).andExpect(jsonPath("$.automations[?(@.key == 'visit-reminders')].enabled").value(false));
		mvc.perform(json(put("/api/v1/automations/visit-reminders"), "{\"enabled\":true}")).andExpect(status().isBadRequest());
		mvc.perform(json(put("/api/v1/automations/credentials"), "{\"enabled\":true,\"recipients\":[\"" + frontId + "\"]}")).andExpect(status().isBadRequest());
		mvc.perform(json(put("/api/v1/automations/credentials"), "{\"enabled\":true,\"recipients\":[\"" + hr + "\"]}")).andExpect(status().isOk());
		provider("Khan", WED.plusDays(30), null);
		operations.credentials(at(WED, 8, 0));
		assertThat(subjects(hr)).hasSize(1);
		assertThat(subjects(ownerId)).isEmpty();
		// The chosen person left: the owner hears instead
		jdbc.update("DELETE FROM memberships WHERE user_id = ?", hr);
		operations.credentials(at(WED.plusDays(16), 8, 0));
		assertThat(subjects(ownerId)).hasSize(1);

		remindersOn();
		for (String bad : List.of("{practice} {date} {time} reply CANCEL to cancel", "{practice} {date} {time} {diagnosis}", "Hi {first name} {date} {time}", "{practice}: come {date}")) {
			mvc.perform(json(put("/api/v1/automations/visit-reminders"), "{\"enabled\":true,\"texts\":{\"text2d\":\"" + bad + "\"}}")).andExpect(status().isBadRequest());
		}
		mvc.perform(json(put("/api/v1/automations/visit-reminders"), "{\"enabled\":true,\"texts\":{\"text2d\":\"{practice}: see you {date}, {time}.\"}}")).andExpect(status().isOk())
				.andExpect(jsonPath("$.automations[?(@.key == 'visit-reminders')].texts.text2d").value("{practice}: see you {date}, {time}. Reply STOP to opt out."));
		mvc.perform(json(put("/api/v1/automations/practice"), "{\"timeZone\":\"America/New_York\"}")).andExpect(status().isBadRequest());

		messages.alert(org, Automation.RECALLS, frontId, "A", null, "/app", false, false);
		mvc.perform(post("/api/v1/automations/alerts/read").cookie(owner)).andExpect(status().isOk());
		mvc.perform(get("/api/v1/automations/alerts").cookie(front)).andExpect(jsonPath("$.length()").value(1));
		mvc.perform(post("/api/v1/automations/alerts/read").cookie(front)).andExpect(jsonPath("$.length()").value(0));
	}
}
