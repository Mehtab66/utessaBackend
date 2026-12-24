package com.crm.crm_backend.marketing.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.marketing.api.dto.MktDtos.AutomationBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.AutomationPreview;
import com.crm.crm_backend.marketing.api.dto.MktDtos.AutomationRunView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.AutomationView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.CheckRow;
import com.crm.crm_backend.marketing.api.dto.MktDtos.RunResult;
import com.crm.crm_backend.marketing.domain.MktAutomation;
import com.crm.crm_backend.marketing.domain.MktAutomationRun;
import com.crm.crm_backend.marketing.domain.MktReviewRequest;
import com.crm.crm_backend.marketing.domain.MktSend;
import com.crm.crm_backend.marketing.domain.MktSettings;
import com.crm.crm_backend.marketing.infrastructure.MktAutomationRepository;
import com.crm.crm_backend.marketing.infrastructure.MktAutomationRunRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Automations: one message (or a review request) when a rule matches a lead or patient. Each person
 * gets it at most once per occasion, and every consent, opt-out and quiet-hours rule still applies.
 */
@Service
public class AutomationService {

	private static final Logger log = LoggerFactory.getLogger(AutomationService.class);

	static final String[] TRIGGERS = { "LEAD_NOT_BOOKED", "NO_VISIT", "BIRTHDAY", "AFTER_VISIT" };
	/** Rules only look this many days past their start, so turning one on does not message years of old records. */
	static final int CATCH_UP_DAYS = 30;

	private final MktAutomationRepository automations;
	private final MktAutomationRunRepository runs;
	private final PatientRepository patients;
	private final NamedParameterJdbcTemplate jdbc;
	private final ConsentService consent;
	private final Dispatcher dispatcher;
	private final ReviewService reviews;
	private final MktSupport support;

	public AutomationService(MktAutomationRepository automations, MktAutomationRunRepository runs, PatientRepository patients,
			NamedParameterJdbcTemplate jdbc, ConsentService consent, Dispatcher dispatcher, ReviewService reviews, MktSupport support) {
		this.automations = automations;
		this.runs = runs;
		this.patients = patients;
		this.jdbc = jdbc;
		this.consent = consent;
		this.dispatcher = dispatcher;
		this.reviews = reviews;
		this.support = support;
	}

	/* ── CRUD ───────────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<AutomationView> list(UserPrincipal p) {
		support.require(p, MktSupport.CAMPAIGNS);
		UUID org = support.orgId();
		return automations.findByOrganizationIdOrderByCreatedAtAsc(org).stream().map(a -> view(org, a)).toList();
	}

	@Transactional
	public AutomationView save(UserPrincipal p, UUID id, AutomationBody b) {
		support.require(p, MktSupport.CAMPAIGNS);
		UUID org = support.orgId();
		MktAutomation a = id == null ? new MktAutomation() : get(org, id);
		if (id == null) {
			a.setOrganizationId(org);
			a.setCreatedBy(p.userId());
			a.setCreatedByName(support.actorName(p));
		}
		String name = MktSupport.clean(b.name());
		if (name == null) {
			throw ApiException.badRequest("Give the automation a name.");
		}
		a.setName(MktSupport.truncate(name, 150));
		a.setTriggerType(MktSupport.oneOf(b.triggerType(), "Rule", TRIGGERS));
		int days = b.triggerDays() == null ? 3 : b.triggerDays();
		if (days < 0 || days > 1095) {
			throw ApiException.badRequest("Days must be between 0 and 1095.");
		}
		a.setTriggerDays(days);
		a.setAction(MktSupport.oneOf(b.action() == null ? "MESSAGE" : b.action(), "Action", "MESSAGE", "REVIEW"));
		a.setChannel(MktSupport.oneOf(b.channel(), "Channel", "SMS", "EMAIL"));
		if ("REVIEW".equals(a.getAction())) {
			if (!"AFTER_VISIT".equals(a.getTriggerType())) {
				throw ApiException.badRequest("Review requests can only follow a visit.");
			}
			a.setPurpose("CARE");
			a.setSubject(null);
			a.setBody("");
		} else {
			a.setPurpose(MktSupport.oneOf(b.purpose(), "Purpose", "CARE", "MARKETING"));
			if ("BIRTHDAY".equals(a.getTriggerType()) && "CARE".equals(a.getPurpose())) {
				throw ApiException.badRequest("Birthday messages count as marketing. Set the purpose to Marketing.");
			}
			a.setSubject(MktSupport.truncate(MktSupport.clean(b.subject()), 255));
			a.setBody(b.body() == null ? "" : b.body().trim());
		}
		boolean active = Boolean.TRUE.equals(b.active());
		if (active && "MESSAGE".equals(a.getAction())) {
			var issues = ContentCheck.check(a.getChannel(), a.getPurpose(), a.getSubject(), a.getBody(), false);
			if (ContentCheck.hasErrors(issues)) {
				throw ApiException.badRequest(issues.stream().filter(i -> "ERROR".equals(i.level())).findFirst().get().message());
			}
		}
		if (active) {
			MktSettings s = support.settings(org);
			List<String> blockers = dispatcher.blockers(s, a.getChannel());
			if (!blockers.isEmpty()) {
				throw ApiException.badRequest(blockers.get(0));
			}
			if ("REVIEW".equals(a.getAction()) && MktSupport.clean(s.getReviewUrl()) == null) {
				throw ApiException.badRequest("Add your public review link in Marketing settings first.");
			}
		}
		boolean turnedOn = active && !a.isActive();
		a.setActive(active);
		a = automations.save(a);
		support.audit(org, p, id == null ? "AUTOMATION_CREATED" : turnedOn ? "AUTOMATION_ON" : "AUTOMATION_UPDATED",
				"AUTOMATION", a.getId(), null, a.getName() + (active ? " (on)" : " (off)"));
		return view(org, a);
	}

	@Transactional
	public void delete(UserPrincipal p, UUID id) {
		support.require(p, MktSupport.CAMPAIGNS);
		UUID org = support.orgId();
		MktAutomation a = get(org, id);
		automations.delete(a);
		support.audit(org, p, "AUTOMATION_DELETED", "AUTOMATION", id, null, a.getName());
	}

	@Transactional(readOnly = true)
	public List<AutomationRunView> runs(UserPrincipal p, UUID id) {
		support.require(p, MktSupport.CAMPAIGNS);
		UUID org = support.orgId();
		get(org, id);
		List<MktAutomationRun> list = runs.findTop200ByOrganizationIdAndAutomationIdOrderByCreatedAtDesc(org, id);
		Map<UUID, Patient> people = ConsentService.byId(patients.findByOrganizationIdAndIdIn(org,
				list.stream().map(MktAutomationRun::getPatientId).distinct().toList()));
		return list.stream().map(r -> new AutomationRunView(r.getId(), r.getPatientId(),
				people.containsKey(r.getPatientId()) ? people.get(r.getPatientId()).getFullName() : "Removed record",
				r.getStatus(), r.getSkipReason(), r.getCreatedAt())).toList();
	}

	/* ── Matching and running ───────────────────────────────────────── */

	record Match(UUID patientId, String runKey, UUID appointmentId) {
	}

	List<Match> matches(MktAutomation a, Instant now) {
		MktSettings s = support.settings(a.getOrganizationId());
		MapSqlParameterSource args = new MapSqlParameterSource("org", a.getOrganizationId())
				.addValue("days", a.getTriggerDays()).addValue("until", a.getTriggerDays() + CATCH_UP_DAYS)
				.addValue("auto", a.getId());
		String sql = switch (a.getTriggerType()) {
			case "LEAD_NOT_BOOKED" -> """
					SELECT p.id AS patient_id, 'once' AS run_key, NULL::uuid AS appt FROM crm_patients p
					WHERE p.organization_id = :org AND p.lifecycle_stage::text = 'LEAD'
					  AND p.lead_status::text NOT IN ('APPOINTMENT_SCHEDULED','SHOWED','CONVERTED','NOT_QUALIFIED','LOST')
					  AND p.created_at <= now() - make_interval(days => :days) AND p.created_at > now() - make_interval(days => :until)
					  AND NOT EXISTS (SELECT 1 FROM crm_appointments ap WHERE ap.patient_id = p.id)
					""";
			case "NO_VISIT" -> """
					SELECT x.patient_id, 'visit:' || x.appt AS run_key, x.appt FROM (
					  SELECT DISTINCT ON (ap.patient_id) ap.patient_id, ap.id AS appt, ap.starts_at
					  FROM crm_appointments ap JOIN crm_patients p ON p.id = ap.patient_id
					  WHERE ap.organization_id = :org AND ap.status::text = 'COMPLETED' AND p.lifecycle_stage::text = 'PATIENT'
					  ORDER BY ap.patient_id, ap.starts_at DESC) x
					WHERE x.starts_at <= now() - make_interval(days => :days) AND x.starts_at > now() - make_interval(days => :until)
					  AND NOT EXISTS (SELECT 1 FROM crm_appointments f WHERE f.patient_id = x.patient_id
					    AND f.status::text IN ('SCHEDULED','CONFIRMED') AND f.starts_at > now())
					""";
			case "BIRTHDAY" -> {
				LocalDate today = LocalDate.ofInstant(now, support.practiceZone(s));
				args.addValue("m", today.getMonthValue()).addValue("d", today.getDayOfMonth()).addValue("y", "year:" + today.getYear());
				yield """
						SELECT p.id AS patient_id, :y AS run_key, NULL::uuid AS appt FROM crm_patients p
						WHERE p.organization_id = :org AND p.date_of_birth IS NOT NULL
						  AND extract(month FROM p.date_of_birth) = :m AND extract(day FROM p.date_of_birth) = :d
						""";
			}
			default -> """
					SELECT ap.patient_id, 'appt:' || ap.id AS run_key, ap.id AS appt FROM crm_appointments ap
					WHERE ap.organization_id = :org AND ap.status::text = 'COMPLETED'
					  AND ap.starts_at <= now() - make_interval(days => :days) AND ap.starts_at > now() - make_interval(days => :until)
					""";
		};
		sql = "SELECT * FROM (" + sql + ") m WHERE NOT EXISTS (SELECT 1 FROM mkt_automation_runs r WHERE r.automation_id = :auto"
				+ " AND r.patient_id = m.patient_id AND r.run_key = m.run_key) LIMIT 2000";
		return jdbc.query(sql, args, (rs, i) -> new Match(rs.getObject("patient_id", UUID.class), rs.getString("run_key"),
				rs.getObject("appt", UUID.class)));
	}

	@Transactional(readOnly = true)
	public AutomationPreview preview(UserPrincipal p, UUID id) {
		support.require(p, MktSupport.CAMPAIGNS);
		UUID org = support.orgId();
		MktAutomation a = get(org, id);
		List<Match> found = matches(a, Instant.now());
		List<Patient> people = patients.findByOrganizationIdAndIdIn(org, found.stream().map(Match::patientId).distinct().toList());
		ConsentService.Gate gate = consent.gate(org, people.stream().map(Patient::getId).toList());
		List<CheckRow> rows = new ArrayList<>();
		long ok = 0;
		for (Patient x : people) {
			String r = gate.reason(x, a.getChannel(), a.getPurpose());
			ok += r == null ? 1 : 0;
			rows.add(new CheckRow(x.getId(), x.getFullName(), r == null ? "SEND" : "SKIP", r));
		}
		return new AutomationPreview(found.size(), ok, rows.size() > 200 ? rows.subList(0, 200) : rows);
	}

	@Transactional
	public RunResult runNow(UserPrincipal p, UUID id) {
		support.require(p, MktSupport.CAMPAIGNS);
		UUID org = support.orgId();
		MktAutomation a = get(org, id);
		if (!a.isActive()) {
			throw ApiException.conflict("Turn the automation on first.");
		}
		RunResult r = run(a, Instant.now());
		support.audit(org, p, "AUTOMATION_RUN", "AUTOMATION", a.getId(), null, a.getName() + ": " + r.sent() + " sent, " + r.skipped() + " skipped");
		return r;
	}

	/** Runs every active automation (called by the background job). */
	@Transactional
	public int runAll(Instant now) {
		int sent = 0;
		for (MktAutomation a : automations.findByActiveTrue()) {
			if (!support.moduleOn(a.getOrganizationId())) {
				continue;
			}
			try {
				sent += (int) run(a, now).sent();
			} catch (RuntimeException e) {
				JobRun.problem(a.getOrganizationId(), e);
				log.warn("Automation {} failed: {}", a.getId(), e.getMessage());
			}
		}
		return sent;
	}

	RunResult run(MktAutomation a, Instant now) {
		UUID org = a.getOrganizationId();
		MktSettings s = support.settings(org);
		if (!dispatcher.blockers(s, a.getChannel()).isEmpty()
				|| ("REVIEW".equals(a.getAction()) && MktSupport.clean(s.getReviewUrl()) == null)) {
			return new RunResult(0, 0, 0);
		}
		List<Match> found = matches(a, now);
		if (found.isEmpty()) {
			a.setLastRunAt(now);
			automations.save(a);
			return new RunResult(0, 0, 0);
		}
		Map<UUID, Patient> people = ConsentService.byId(patients.findByOrganizationIdAndIdIn(org,
				found.stream().map(Match::patientId).distinct().toList()));
		ConsentService.Gate gate = consent.gate(org, people.keySet());
		String practice = dispatcher.practiceName(org, s);
		Dispatcher.Message m = new Dispatcher.Message("AUTOMATION", a.getId(), a.getChannel(), a.getPurpose(), a.getSubject(),
				a.getBody(), a.getCreatedBy());
		long sent = 0;
		long skipped = 0;
		for (Match match : found) {
			Patient x = people.get(match.patientId());
			if (x == null) {
				continue;
			}
			MktAutomationRun run = new MktAutomationRun();
			run.setOrganizationId(org);
			run.setAutomationId(a.getId());
			run.setPatientId(x.getId());
			run.setRunKey(match.runKey());
			if ("REVIEW".equals(a.getAction())) {
				MktReviewRequest r = reviews.ask(org, gate, x, a.getChannel(), match.appointmentId(), s, practice, null);
				run.setStatus(r.getStatus());
				run.setSkipReason(r.getSkipReason());
				run.setSendId(r.getSendId());
			} else {
				MktSend send = dispatcher.dispatch(org, gate, x, m, s, null, null, practice, now);
				run.setStatus("DEFERRED".equals(send.getStatus()) ? "QUEUED" : send.getStatus());
				run.setSkipReason(MktSupport.truncate(send.getSkipReason() != null ? send.getSkipReason() : send.getError(), 250));
				run.setSendId(send.getId());
			}
			runs.save(run);
			if ("SKIPPED".equals(run.getStatus()) || "FAILED".equals(run.getStatus())) {
				skipped++;
			} else {
				sent++;
			}
		}
		a.setLastRunAt(now);
		automations.save(a);
		return new RunResult(found.size(), sent, skipped);
	}

	private MktAutomation get(UUID org, UUID id) {
		return automations.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Automation not found."));
	}

	private AutomationView view(UUID org, MktAutomation a) {
		long sent = runs.countByOrganizationIdAndAutomationIdAndStatus(org, a.getId(), "SENT")
				+ runs.countByOrganizationIdAndAutomationIdAndStatus(org, a.getId(), "QUEUED");
		long skipped = runs.countByOrganizationIdAndAutomationIdAndStatus(org, a.getId(), "SKIPPED");
		return new AutomationView(a.getId(), a.getName(), a.getTriggerType(), a.getTriggerDays(), a.getAction(), a.getChannel(),
				a.getPurpose(), a.getSubject(), a.getBody(), a.isActive(), a.getLastRunAt(), sent, skipped, a.getCreatedByName(),
				a.getCreatedAt());
	}
}
