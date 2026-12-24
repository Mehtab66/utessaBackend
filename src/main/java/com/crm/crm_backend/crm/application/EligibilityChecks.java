package com.crm.crm_backend.crm.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.billing.application.EntitlementService;
import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.crm.api.dto.InsuranceDtos.Check;
import com.crm.crm_backend.crm.api.dto.InsuranceDtos.Coverage;
import com.crm.crm_backend.crm.api.dto.InsuranceDtos.InsuranceInfo;
import com.crm.crm_backend.crm.application.EligibilityClient.Account;
import com.crm.crm_backend.crm.application.EligibilityClient.Answer;
import com.crm.crm_backend.crm.application.EligibilityClient.Payer;
import com.crm.crm_backend.crm.application.EligibilityClient.Person;
import com.crm.crm_backend.crm.application.EligibilityClient.Question;
import com.crm.crm_backend.crm.application.EligibilityClient.Summary;
import com.crm.crm_backend.crm.application.ReferralService.StatusMoved;
import com.crm.crm_backend.crm.domain.ActivityType;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.domain.Referral;
import com.crm.crm_backend.crm.domain.ReferralStatus;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.crm.infrastructure.ReferralRepository;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import jakarta.annotation.PreDestroy;

/**
 * Asks insurers whether a patient is covered: when staff press the button, when a referral is accepted and two days
 * before the visit. The insurer can take two minutes, so checks wait in a queue and run outside any transaction.
 * A bad answer makes a task. It never declines or stops a patient.
 */
@Service
public class EligibilityChecks {

	private static final Logger log = LoggerFactory.getLogger(EligibilityChecks.class);
	/** Minutes until the next try when the insurer does not answer. Insurers can be down for hours. */
	private static final int[] WAIT = { 1, 5, 30, 120, 360 };

	private final JdbcTemplate jdbc;
	private final InsuranceService insurance;
	private final AvailityAccounts accounts;
	private final EligibilityClient client;
	private final TokenCipher cipher;
	private final CrmSupport support;
	private final PatientRepository patients;
	private final ReferralRepository referrals;
	private final TaskService tasks;
	private final EntitlementService entitlements;
	private final ObjectMapper json = JsonMapper.builder().addModule(new JavaTimeModule()).build();
	private final TransactionTemplate tx;
	private final ExecutorService workers = Executors.newFixedThreadPool(3, r -> {
		Thread t = new Thread(r, "eligibility");
		t.setDaemon(true);
		return t;
	});

	private final AtomicReference<RuntimeException> stopped = new AtomicReference<>();

	@Value("${eligibility.job-enabled:true}")
	private boolean jobEnabled;

	public EligibilityChecks(JdbcTemplate jdbc, InsuranceService insurance, AvailityAccounts accounts, EligibilityClient client, TokenCipher cipher,
			CrmSupport support, PatientRepository patients, ReferralRepository referrals, TaskService tasks, EntitlementService entitlements,
			PlatformTransactionManager tm) {
		this.jdbc = jdbc;
		this.insurance = insurance;
		this.accounts = accounts;
		this.client = client;
		this.cipher = cipher;
		this.support = support;
		this.patients = patients;
		this.referrals = referrals;
		this.tasks = tasks;
		this.entitlements = entitlements;
		this.tx = new TransactionTemplate(tm);
		this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
	}

	// ── reading ─────────────────────────────────────────────────────────

	public InsuranceInfo info(UserPrincipal who, UUID patientId, UUID referralId) {
		InsuranceService.requireAccess(who);
		Patient p = support.requirePatient(patientId);
		Referral r = referral(patientId, referralId);
		Coverage first = insurance.coverage(p, InsuranceService.PRIMARY, r);
		Coverage second = insurance.coverage(p, InsuranceService.SECONDARY, r);
		Account a = accounts.of(support.orgId());
		List<Check> checks = jdbc.query("SELECT * FROM crm_eligibility_checks WHERE organization_id = ? AND patient_id = ? ORDER BY created_at DESC LIMIT 20",
				(rs, i) -> check(rs, first, second, a.live()), support.orgId(), patientId);
		return new InsuranceInfo(a.mode(), problem(support.orgId(), a), "SELF_PAY".equals(p.getCoverageType()) && first == null, first, second,
				insurance.missing(p, first), second == null ? List.of() : insurance.missing(p, second), checks);
	}

	private Referral referral(UUID patientId, UUID referralId) {
		return referralId == null ? null : referrals.findByIdAndOrganizationId(referralId, support.orgId()).filter(x -> x.getPatientId().equals(patientId))
				.orElseThrow(() -> ApiException.notFound("Referral not found."));
	}

	private Check check(ResultSet rs, Coverage first, Coverage second, boolean live) throws SQLException {
		Coverage now = InsuranceService.PRIMARY.equals(rs.getString("coverage_rank")) ? first : second;
		return new Check(rs.getObject("id", UUID.class), rs.getString("coverage_rank"), rs.getString("reason"), rs.getString("status"), rs.getString("outcome"),
				rs.getString("payer_name"), rs.getString("member_id"), rs.getObject("visit_on", LocalDate.class), open(rs.getString("summary_enc")),
				rs.getString("error_text"), rs.getBoolean("test_mode"),
				rs.getBoolean("test_mode") != live && fits(now, rs.getString("payer_id"), rs.getString("member_id")),
				rs.getString("requested_by_name"), rs.getTimestamp("created_at").toInstant(),
				rs.getTimestamp("finished_at") == null ? null : rs.getTimestamp("finished_at").toInstant());
	}

	private static boolean fits(Coverage now, String payerId, String memberId) {
		return now != null && InsuranceService.same(now.payerId(), payerId) && InsuranceService.same(now.memberId(), memberId);
	}

	private Summary open(String enc) {
		if (enc == null) {
			return null;
		}
		try {
			return json.readValue(cipher.decrypt(enc), Summary.class);
		} catch (JsonProcessingException ex) {
			return null;
		}
	}

	private String seal(Summary s) {
		try {
			return s == null ? null : cipher.encrypt(json.writeValueAsString(s));
		} catch (JsonProcessingException ex) {
			throw new IllegalStateException(ex);
		}
	}

	/** Why this practice can't check anything now, or null. */
	private String problem(UUID org, Account a) {
		if (!a.on()) {
			return (a.own() ? "Your practice's Availity connection does not work. An owner or admin can check it on the Integrations page."
					: "Your practice is not connected to Availity yet. An owner or admin can connect it on the Integrations page.")
					+ " Until then, call the insurer or use its website, then record the result.";
		}
		if (a.live() && insurance.used(org, a.own()) >= a.monthlyLimit()) {
			return "Your practice used its " + a.monthlyLimit() + " insurance checks for this month. "
					+ (a.own() ? "An owner or admin can change the limit on the Integrations page." : "Please contact Utessa support.");
		}
		return null;
	}

	public List<Payer> payers(UserPrincipal who, String q) {
		InsuranceService.requireAccess(who);
		String query = CrmSupport.clean(q);
		Account a = accounts.of(support.orgId());
		if (!a.on() || query == null || query.length() < 2) { // test mode lists Availity's sandbox insurers
			return List.of();
		}
		return client.payers(a, CrmSupport.truncate(query, 80));
	}

	// ── asking ──────────────────────────────────────────────────────────

	/** Staff pressed "Check now". */
	public void ask(UserPrincipal who, UUID patientId, String rank, UUID referralId) {
		InsuranceService.requireAccess(who);
		String r = rank == null ? InsuranceService.PRIMARY : rank;
		InsuranceService.requireRank(r);
		Account a = accounts.of(support.orgId());
		String problem = problem(support.orgId(), a);
		if (problem != null) {
			throw ApiException.conflict(problem);
		}
		Patient p = support.requirePatient(patientId);
		Referral ref = referral(patientId, referralId);
		Coverage c = insurance.coverage(p, r, ref);
		List<String> missing = insurance.missing(p, c);
		if (!missing.isEmpty()) {
			throw ApiException.badRequest("Missing: " + String.join(", ", missing) + ".");
		}
		// An earlier try may be waiting for its next turn: this click asks right now
		boolean added = Boolean.TRUE.equals(tx.execute(s -> jdbc.update(
				"UPDATE crm_eligibility_checks SET next_attempt_at = NOW() WHERE patient_id = ? AND coverage_rank = ? AND status = 'QUEUED'", patientId, r) > 0
				|| queue(who, p, ref, r, "STAFF", a)));
		if (!added) {
			throw ApiException.conflict("This check is already running.");
		}
		start();
	}

	private boolean queue(UserPrincipal who, Patient p, Referral r, String rank, String reason, Account a) {
		return jdbc.update("INSERT INTO crm_eligibility_checks (id, organization_id, patient_id, referral_id, coverage_rank, reason, status, visit_on, test_mode, own_account, "
				+ "requested_by, requested_by_name) VALUES (?, ?, ?, ?, ?, ?, 'QUEUED', ?, ?, ?, ?, ?) "
				+ "ON CONFLICT (patient_id, coverage_rank) WHERE status <> 'DONE' DO NOTHING",
				UUID.randomUUID(), p.getOrganizationId(), p.getId(), r == null ? null : r.getId(), rank, reason, visitDay(r), !a.live(), a.own(),
				who == null ? null : who.userId(), who == null ? "Utessa" : support.actorName(who)) > 0;
	}

	private static LocalDate visitDay(Referral r) {
		return r == null || r.getAppointmentAt() == null ? null : r.getAppointmentAt().atZone(ZoneId.systemDefault()).toLocalDate();
	}

	/** We accepted an incoming referral. */
	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
	public void accepted(StatusMoved e) {
		Referral r = e.referral();
		if (!r.isOutbound() && r.getStatus() == ReferralStatus.INSURANCE_VERIFICATION && e.before() != ReferralStatus.INSURANCE_VERIFICATION
				&& e.before() != ReferralStatus.AUTHORIZATION_PENDING) {
			automatic(r.getOrganizationId(), r.getId(), "ACCEPTED");
		}
	}

	private record Due(UUID org, UUID referral) {
	}

	/** Once for every booked visit of an incoming referral, two days before. Skipped when somebody checked in the last two days. */
	public void beforeVisits() {
		for (Due d : jdbc.query("SELECT r.organization_id, r.id FROM crm_referrals r JOIN crm_eligibility_settings s ON s.organization_id = r.organization_id AND s.before_visit "
				+ "WHERE r.direction = 'INBOUND' AND r.status = 'SCHEDULED' AND r.appointment_at BETWEEN NOW() AND NOW() + INTERVAL '2 days' "
				+ "AND NOT EXISTS (SELECT 1 FROM crm_eligibility_checks c WHERE c.patient_id = r.patient_id AND c.coverage_rank = 'PRIMARY' "
				+ "AND (c.status <> 'DONE' OR c.created_at > NOW() - INTERVAL '2 days' OR c.reason = 'BEFORE_VISIT' AND c.created_at > NOW() - INTERVAL '3 days'))",
				(rs, i) -> new Due(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)))) {
			automatic(d.org(), d.referral(), "BEFORE_VISIT");
		}
	}

	/** Runs for the practice, not for a person. A problem here must never disturb what started it. */
	private void automatic(UUID org, UUID referralId, String reason) {
		try {
			Account a = accounts.of(org);
			if (!a.live() || !insurance.automatic(org, "BEFORE_VISIT".equals(reason)) || !entitlements.forOrganization(org).allows(BillingModule.CRM)
					|| problem(org, a) != null) {
				return;
			}
			TenantContext.callAs(org, () -> tx.execute(s -> {
				queueOrExplain(org, referralId, reason, a);
				return null;
			}));
			JobRun.ok(1);
			start();
		} catch (RuntimeException ex) {
			JobRun.problem(org, ex);
			log.warn("Automatic insurance check for referral {} was not started: {}", referralId, ex.getClass().getSimpleName());
		}
	}

	private void queueOrExplain(UUID org, UUID referralId, String reason, Account a) {
		Referral r = referrals.findByIdAndOrganizationId(referralId, org).orElseThrow();
		Patient p = support.requirePatient(r.getPatientId());
		Coverage c = insurance.coverage(p, InsuranceService.PRIMARY, r);
		if (c == null && "SELF_PAY".equals(p.getCoverageType())) {
			return;
		}
		List<String> missing = insurance.missing(p, c);
		if (missing.isEmpty()) {
			queue(null, p, r, InsuranceService.PRIMARY, reason, a);
		} else {
			jdbc.update("INSERT INTO crm_eligibility_checks (id, organization_id, patient_id, referral_id, coverage_rank, reason, status, outcome, payer_name, "
					+ "payer_id, member_id, visit_on, error_code, error_text, finished_at, requested_by_name) "
					+ "VALUES (?, ?, ?, ?, 'PRIMARY', ?, 'DONE', 'UNCONFIRMED', ?, ?, ?, ?, 'MISSING', ?, NOW(), 'Utessa')",
					UUID.randomUUID(), org, p.getId(), r.getId(), reason, c == null ? null : c.payerName(), c == null ? null : c.payerId(),
					c == null ? null : c.memberId(), visitDay(r), "Not checked. Missing: " + String.join(", ", missing) + ".");
			task(p, r, "check the insurance of " + p.getFullName() + ", something is missing");
		}
	}

	private void task(Patient p, Referral r, String title) {
		tasks.createSystemTask(null, p.getId(), null, r == null ? null : r.getId(), TaskService.REFERRAL_PREFIX + title, "FOLLOW_UP",
				r == null ? p.getPriority() : r.getPriority(), Instant.now(), r == null ? p.getOwnerUserId() : r.getAssignedUserId());
	}

	// ── the queue ───────────────────────────────────────────────────────

	/** The answers come on our own threads, so a slow insurer never holds up the app's other timed jobs. */
	private void start() {
		if (jobEnabled) {
			workers.submit(this::drain);
		}
	}

	@ScheduledJob(key = "insurance-checks", name = "Insurance checks", group = "Patient Access", every = "${eligibility.interval-ms:30000}",
			about = "Asks insurers about coverage, and asks again when they do not answer.")
	public void scheduled() {
		// The answers come on other threads, so a queue that stopped is reported with the next run
		RuntimeException ex = stopped.getAndSet(null);
		if (ex != null) {
			JobRun.failed(ex);
		}
		start();
	}

	@ScheduledJob(key = "insurance-before-visits", name = "Insurance checks before visits", group = "Patient Access", every = "${eligibility.visits-interval-ms:3600000}",
			about = "Starts a check for booked visits in the next 2 days.")
	public void scheduledVisits() {
		if (jobEnabled) {
			beforeVisits();
		}
	}

	@PreDestroy
	void stop() {
		workers.shutdownNow();
	}

	/** Works until nothing is waiting. */
	public void drain() {
		try {
			UUID id;
			while ((id = tx.execute(s -> claim())) != null) {
				run(id);
			}
		} catch (RuntimeException ex) {
			stopped.set(ex);
			log.warn("Insurance check queue stopped: {}", ex.getClass().getSimpleName(), ex);
		}
	}

	/** One waiting check, or one whose server stopped in the middle. */
	private UUID claim() {
		return jdbc.queryForList("UPDATE crm_eligibility_checks SET status = 'CHECKING', started_at = NOW() WHERE id = (SELECT id FROM crm_eligibility_checks "
				+ "WHERE (status = 'QUEUED' AND next_attempt_at <= NOW()) OR (status = 'CHECKING' AND started_at < NOW() - INTERVAL '10 minutes') "
				+ "ORDER BY next_attempt_at LIMIT 1 FOR UPDATE SKIP LOCKED) RETURNING id", UUID.class).stream().findFirst().orElse(null);
	}

	private record Job(UUID id, UUID org, UUID patient, UUID referral, String rank, LocalDate visitOn, int attempts, boolean test, boolean own) {
	}

	private void run(UUID id) {
		Job j = jdbc.queryForObject("SELECT * FROM crm_eligibility_checks WHERE id = ?", (rs, i) -> new Job(id, rs.getObject("organization_id", UUID.class),
				rs.getObject("patient_id", UUID.class), rs.getObject("referral_id", UUID.class), rs.getString("coverage_rank"),
				rs.getObject("visit_on", LocalDate.class), rs.getInt("attempts"), rs.getBoolean("test_mode"),
				rs.getBoolean("own_account")), id);
		TenantContext.callAs(j.org(), () -> {
			Answer a;
			try {
				Account account = accounts.of(j.org());
				if (!account.on() || account.live() == j.test() || account.own() != j.own()) {
					// Never a real patient into a test, a made-up answer into a real check, or a bill to somebody else
					a = Answer.problem("ACCOUNT", "The connection to Availity was changed. Please check again.", false);
				} else {
					Question q = tx.execute(s -> prepare(j));
					a = q == null ? Answer.problem("MISSING", "The insurance was changed. Please check again.", false) : client.check(account, q);
				}
			} catch (RuntimeException ex) {
				log.warn("Insurance check {} failed: {}", id, ex.getClass().getSimpleName());
				a = Answer.problem("ERROR", "The check did not work.", true);
			}
			Answer answer = a;
			tx.executeWithoutResult(s -> finish(j, answer));
			return null;
		});
	}

	/** What we ask, from the records as they are now. Null when something is missing meanwhile. */
	private Question prepare(Job j) {
		Patient p = support.requirePatient(j.patient());
		Coverage c = insurance.coverage(p, j.rank(), j.referral() == null ? null : referrals.findByIdAndOrganizationId(j.referral(), j.org()).orElse(null));
		if (!insurance.missing(p, c).isEmpty()) {
			return null;
		}
		jdbc.update("UPDATE crm_eligibility_checks SET payer_name = ?, payer_id = ?, member_id = ?, attempts = attempts + 1 WHERE id = ?", c.payerName(), c.payerId(),
				c.memberId(), j.id());
		return question(p, c, j.visitOn());
	}

	private Question question(Patient p, Coverage c, LocalDate visitOn) {
		String gender = "Female".equals(p.getGender()) ? "F" : "Male".equals(p.getGender()) ? "M" : null;
		String state = p.getState() != null && p.getState().trim().matches("[A-Za-z]{2}") ? p.getState().trim().toUpperCase() : null;
		InsuranceService.Practice us = insurance.practice(p.getOrganizationId());
		return new Question(c.payerId(), us.npi(), us.taxId(), us.name(), c.memberId(), c.groupNumber(),
				new Person(p.getFirstName(), p.getLastName(), p.getDateOfBirth(), gender, state), switch (c.holder()) {
					case "SELF" -> "18";
					case "SPOUSE" -> "01";
					case "PARENT" -> "19";
					default -> "G8";
				}, visitOn);
	}

	private void finish(Job j, Answer a) {
		if (a.again() && j.attempts() < WAIT.length) {
			int minutes = WAIT[j.attempts()];
			jdbc.update("UPDATE crm_eligibility_checks SET status = 'QUEUED', next_attempt_at = NOW() + make_interval(mins => ?), error_code = ?, error_text = ?, "
					+ "attempts = GREATEST(attempts, ?) WHERE id = ?", minutes, a.code(),
					a.message() + " Utessa tries again in " + (minutes == 1 ? "a minute." : minutes < 60 ? minutes + " minutes." : minutes / 60 + " hours."),
					j.attempts() + 1, j.id());
			return;
		}
		String text = a.message() == null ? null : a.again() ? a.message() + " Call the insurer or try later." : a.message();
		jdbc.update("UPDATE crm_eligibility_checks SET status = 'DONE', outcome = ?, error_code = ?, error_text = ?, summary_enc = ?, finished_at = NOW() WHERE id = ?",
				a.outcome(), a.code(), text, seal(a.summary()), j.id());
		if (j.test()) {
			return; // a made-up answer must not change anything about a patient
		}

		Patient p = support.requirePatient(j.patient());
		Referral r = j.referral() == null ? null : referrals.lock(j.referral(), j.org()).orElse(null);
		boolean first = InsuranceService.PRIMARY.equals(j.rank());
		String result = "ACTIVE".equals(a.outcome()) ? "active" : "INACTIVE".equals(a.outcome()) ? "not active" : "could not confirm";
		var line = support.log(null, ActivityType.SYSTEM, p.getId(), null, r == null ? null : r.getId(),
				(first ? "Insurance" : "Second insurance") + " checked with the insurer: " + result, text);
		line.setActorName("Utessa");
		support.save(line);

		// Somebody changed the insurance while we asked: the answer stays in the list, but says nothing about the new one
		Coverage now = insurance.coverage(p, j.rank(), r);
		boolean current = jdbc.query("SELECT payer_id, member_id FROM crm_eligibility_checks WHERE id = ?",
				(rs, i) -> fits(now, rs.getString(1), rs.getString(2)), j.id()).contains(true);
		if (!current) {
			return;
		}
		boolean active = "ACTIVE".equals(a.outcome());
		if (first && !"UNCONFIRMED".equals(a.outcome())) {
			p.setInsuranceVerified(active);
			patients.save(p);
			if (r != null && !r.isOutbound() && r.isOpen()) {
				r.setInsuranceStatus(a.outcome());
				referrals.save(r);
			}
		}
		if (!active && (r == null || r.isOpen())) {
			task(p, r, "INACTIVE".equals(a.outcome()) ? "insurance of " + p.getFullName() + " is not active, call the patient"
					: "could not confirm the insurance of " + p.getFullName() + ", call the insurer");
		}
	}
}
