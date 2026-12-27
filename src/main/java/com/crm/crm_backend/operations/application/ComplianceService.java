package com.crm.crm_backend.operations.application;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.automations.application.Automation;
import com.crm.crm_backend.automations.application.AutomationStore;
import com.crm.crm_backend.operations.api.dto.OpsDtos.ComplianceItem;
import com.crm.crm_backend.operations.api.dto.OpsDtos.ProviderCompliance;
import com.crm.crm_backend.operations.domain.EmploymentStatus;
import com.crm.crm_backend.operations.domain.Facility;
import com.crm.crm_backend.operations.domain.Payer;
import com.crm.crm_backend.operations.domain.PayerEnrollment;
import com.crm.crm_backend.operations.domain.Privilege;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.domain.TrackerRow;
import com.crm.crm_backend.operations.domain.TrackerTab;
import com.crm.crm_backend.operations.domain.OpsFile;
import com.crm.crm_backend.operations.infrastructure.FacilityRepository;
import com.crm.crm_backend.operations.infrastructure.OpsFileRepository;
import com.crm.crm_backend.operations.infrastructure.PayerEnrollmentRepository;
import com.crm.crm_backend.operations.infrastructure.PayerRepository;
import com.crm.crm_backend.operations.infrastructure.PrivilegeRepository;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.operations.infrastructure.TrackerRowRepository;
import com.crm.crm_backend.operations.infrastructure.TrackerTabRepository;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * One compliance picture per provider: credentials and their expirations, payer enrollments,
 * hospital privileges and tracker dates (malpractice, peer review, contracts, CME, onboarding).
 */
@Service
public class ComplianceService {

	static final int DUE_WINDOW_DAYS = 90;
	/** It comes back every 120 days, so 90 days would show it as due almost always. */
	private static final int CAQH_WINDOW_DAYS = 30;
	public static final String CAQH_ATTESTATION = "CAQH attestation";
	/** Start of the source key of a credential task. */
	public static final String TASK_KEY = "ops-compliance:";
	private static final Set<String> WAITING_ENROLLMENT = Set.of("Application submitted", "In process");
	private static final Set<String> UNFINISHED_ENROLLMENT = Set.of("Not started", "Application submitted", "In process", "Additional info requested");
	/** Enrollments that ended or were never wanted say nothing about readiness. */
	private static final Set<String> CLOSED_ENROLLMENT = Set.of("Not participating (by choice)", "Terminated");
	private static final Set<String> OPEN_PRIVILEGE = Set.of("Application submitted", "Credentials committee review", "MEC / board approval pending");

	private final OpsSupport ops;
	private final OpsDefaultsService defaults;
	private final StaffMemberRepository staffRepository;
	private final PayerRepository payerRepository;
	private final PayerEnrollmentRepository enrollmentRepository;
	private final FacilityRepository facilityRepository;
	private final PrivilegeRepository privilegeRepository;
	private final TrackerTabRepository tabRepository;
	private final TrackerRowRepository rowRepository;
	private final OpsFileRepository fileRepository;
	private final org.springframework.beans.factory.ObjectProvider<com.crm.crm_backend.projects.application.PmAutoService> pmAuto;
	private final AutomationStore automations;
	private final OfficialChecks checks;
	private final ApplicationFile application;

	public ComplianceService(
			OpsSupport ops,
			OpsDefaultsService defaults,
			StaffMemberRepository staffRepository,
			PayerRepository payerRepository,
			PayerEnrollmentRepository enrollmentRepository,
			FacilityRepository facilityRepository,
			PrivilegeRepository privilegeRepository,
			TrackerTabRepository tabRepository,
			TrackerRowRepository rowRepository,
			OpsFileRepository fileRepository,
			org.springframework.beans.factory.ObjectProvider<com.crm.crm_backend.projects.application.PmAutoService> pmAuto,
			AutomationStore automations,
			OfficialChecks checks,
			ApplicationFile application
	) {
		this.application = application;
		this.ops = ops;
		this.defaults = defaults;
		this.staffRepository = staffRepository;
		this.payerRepository = payerRepository;
		this.enrollmentRepository = enrollmentRepository;
		this.facilityRepository = facilityRepository;
		this.privilegeRepository = privilegeRepository;
		this.tabRepository = tabRepository;
		this.rowRepository = rowRepository;
		this.fileRepository = fileRepository;
		this.pmAuto = pmAuto;
		this.automations = automations;
		this.checks = checks;
	}

	@Transactional
	public List<ProviderCompliance> providers(UserPrincipal principal) {
		ops.require(principal, OpsSupport.CREDS);
		UUID org = ops.orgId();
		defaults.ensurePayers(org);
		defaults.ensureTrackers(org);
		List<ProviderCompliance> out = new ArrayList<>();
		List<Checked> checked = check(org, LocalDate.now());
		checked.forEach(c -> out.add(c.result()));
		try {
			mirrorDueItemsToProjects(org, checked);
		} catch (RuntimeException ignored) {
			// Projects auto-create must never break the compliance page.
		}
		return out;
	}

	/** A provider with what the compliance page says about them. */
	public record Checked(StaffMember provider, ProviderCompliance result) {
	}

	/** The compliance page's answer for every provider who still works here. Only reads, so jobs can use it too. */
	@Transactional(readOnly = true)
	public List<Checked> check(UUID org, LocalDate today) {
		Map<UUID, Payer> payers = payerRepository.findByOrganizationIdOrderBySortOrderAscNameAsc(org).stream().collect(Collectors.toMap(Payer::getId, Function.identity()));
		Map<UUID, Facility> facilities = facilityRepository.findByOrganizationIdOrderByNameAsc(org).stream().collect(Collectors.toMap(Facility::getId, Function.identity()));
		Map<UUID, TrackerTab> tabs = tabRepository.findByOrganizationIdAndScopeOrderBySortOrderAscNameAsc(org, "PROVIDER").stream().collect(Collectors.toMap(TrackerTab::getId, Function.identity()));
		Map<UUID, List<PayerEnrollment>> enrollments = enrollmentRepository.findByOrganizationId(org).stream().collect(Collectors.groupingBy(PayerEnrollment::getStaffId));
		Map<UUID, List<Privilege>> privileges = privilegeRepository.findByOrganizationId(org).stream().collect(Collectors.groupingBy(Privilege::getStaffId));
		Map<UUID, List<TrackerRow>> rows = rowRepository.findByOrganizationId(org).stream().filter(r -> tabs.containsKey(r.getTabId())).collect(Collectors.groupingBy(TrackerRow::getStaffId));
		Map<UUID, List<OpsFile>> files = fileRepository.findByOrganizationIdAndSpaceOrderByCreatedAtDesc(org, "VAULT").stream()
				.filter(f -> f.getStaffId() != null)
				.collect(Collectors.groupingBy(OpsFile::getStaffId));

		Map<UUID, List<OfficialChecks.Finding>> findings = checks.problems(org);
		Map<UUID, ApplicationFile.History> histories = application.histories(org, today);
		List<Checked> out = new ArrayList<>();
		for (StaffMember m : staffRepository.findByOrganizationIdAndProviderOrderByLastNameAscFirstNameAsc(org, true)) {
			if (m.getStatus() == EmploymentStatus.INACTIVE) {
				continue;
			}
			out.add(new Checked(m, evaluate(m, today, payers, facilities, tabs,
					enrollments.getOrDefault(m.getId(), List.of()),
					privileges.getOrDefault(m.getId(), List.of()),
					rows.getOrDefault(m.getId(), List.of()),
					files.getOrDefault(m.getId(), List.of()),
					findings.getOrDefault(m.getId(), List.of()),
					histories.getOrDefault(m.getId(), new ApplicationFile.History(false, false)))));
		}
		return out;
	}

	public enum PayerProblem {
		DENIED, INFO_REQUESTED, FOLLOW_UP_LATE, SLOW
	}

	/** One payer application that waits for the practice. {@code since} is the follow-up day, or the day it was sent. */
	public record PayerIssue(UUID enrollmentId, StaffMember provider, String payer, PayerProblem problem, LocalDate since, Integer usualDays, UUID ownerUserId) {
	}

	/** Every payer application of a working provider that someone should act on. Only reads. */
	@Transactional(readOnly = true)
	public List<PayerIssue> payerIssues(UUID org, LocalDate today) {
		Map<UUID, Payer> payers = payerRepository.findByOrganizationIdOrderBySortOrderAscNameAsc(org).stream().collect(Collectors.toMap(Payer::getId, Function.identity()));
		Map<UUID, List<PayerEnrollment>> enrollments = enrollmentRepository.findByOrganizationId(org).stream().collect(Collectors.groupingBy(PayerEnrollment::getStaffId));
		List<PayerIssue> out = new ArrayList<>();
		for (StaffMember m : staffRepository.findByOrganizationIdAndProviderOrderByLastNameAscFirstNameAsc(org, true)) {
			if (m.getStatus() == EmploymentStatus.INACTIVE) {
				continue;
			}
			List<PayerEnrollment> mine = enrollments.getOrDefault(m.getId(), List.of());
			for (PayerEnrollment e : mine) {
				Payer p = payers.get(e.getPayerId());
				PayerProblem problem = problem(e, p, today);
				if (problem != null) {
					out.add(new PayerIssue(e.getId(), m, payerLabel(e, p, mine), problem, problem == PayerProblem.SLOW ? e.getSubmittedOn() : e.getFollowUpOn(),
							p == null ? null : p.getTypicalDays(), e.getOwnerUserId()));
				}
			}
		}
		return out;
	}

	/** What is wrong with an application, or null. It is not slow while a follow-up day is planned. */
	private static PayerProblem problem(PayerEnrollment e, Payer p, LocalDate today) {
		if ("Denied".equals(e.getStatus())) {
			return PayerProblem.DENIED;
		}
		if ("Additional info requested".equals(e.getStatus())) {
			return PayerProblem.INFO_REQUESTED;
		}
		if (!WAITING_ENROLLMENT.contains(e.getStatus())) {
			return null;
		}
		if (e.getFollowUpOn() != null) {
			return e.getFollowUpOn().isBefore(today) ? PayerProblem.FOLLOW_UP_LATE : null;
		}
		return p != null && p.getTypicalDays() != null && e.getSubmittedOn() != null && e.getSubmittedOn().plusDays(p.getTypicalDays()).isBefore(today)
				? PayerProblem.SLOW : null;
	}

	/** The payer's short name, with state, group and plan when the provider has this payer more than once. */
	private static String payerLabel(PayerEnrollment e, Payer p, List<PayerEnrollment> mine) {
		String name = p == null ? "Payer" : p.getShortName();
		if (mine.stream().filter(o -> o.getPayerId().equals(e.getPayerId())).count() < 2) {
			return name;
		}
		String which = java.util.stream.Stream.of(e.getState(), e.getGroupInfo(), e.getProducts()).filter(v -> v != null && !v.isBlank()).collect(Collectors.joining(", "));
		return which.isEmpty() ? name : name + " (" + which + ")";
	}

	/** When Projects auto-from-Ops is on, opens one task for each overdue/due credential. Returns the keys of what is due now. */
	public Set<String> mirrorDueItemsToProjects(UUID org, List<Checked> providers) {
		Set<String> due = new java.util.HashSet<>();
		com.crm.crm_backend.projects.application.PmAutoService auto = pmAuto.getIfAvailable();
		if (auto == null || !automations.settings(org, Automation.CREDENTIAL_TASKS).enabled()) {
			return due;
		}
		for (Checked c : providers) {
			StaffMember m = c.provider();
			for (ComplianceItem item : c.result().openItems()) {
				if (!"EXPIRED".equals(item.state()) && !"DUE".equals(item.state())) {
					continue;
				}
				String source = TASK_KEY + m.getId() + ":" + item.kind() + ":" + item.label() + ":" + item.dueOn();
				due.add(source);
				auto.fromOpsCompliance(org, source, "Credential due: " + item.kind(), m.getId(),
						OpsSupport.displayName(m), item.dueOn(), null);
			}
		}
		return due;
	}

	ProviderCompliance evaluate(StaffMember m, LocalDate today, Map<UUID, Payer> payers, Map<UUID, Facility> facilities,
			Map<UUID, TrackerTab> tabs, List<PayerEnrollment> enrollments, List<Privilege> privileges, List<TrackerRow> rows,
			List<OpsFile> files, List<OfficialChecks.Finding> findings, ApplicationFile.History history) {
		Tally t = new Tally(today);

		// Core credentials on the provider record
		if (m.getLicenseNumber() == null) {
			t.missing("License", "State license not on file");
		} else {
			t.expiry("License", "State license", m.getLicenseExpiresOn(), m.getLicenseNumber());
		}
		if (m.getNpi() == null) {
			t.missing("NPI", "Individual NPI not on file");
		} else {
			t.ok();
		}
		if (m.getCaqhId() == null) {
			t.missing("CAQH", "CAQH ProView ID not on file");
		} else if (m.getCaqhAttestedOn() == null) {
			t.missing("CAQH", CAQH_ATTESTATION + " date not set");
		} else {
			t.expiry("CAQH", CAQH_ATTESTATION, OfficialChecks.caqhDue(m), null, CAQH_WINDOW_DAYS);
		}
		for (OfficialChecks.Finding f : findings) {
			t.action("Checks", "CONFIRMED".equals(f.status()) ? f.title().replace("Possible match", "Confirmed match") : f.title(), null);
		}
		if (m.getDeaNumber() != null) {
			t.expiry("DEA", "DEA registration", m.getDeaExpiresOn(), null);
		}
		if (m.getBoardExpiresOn() != null) {
			t.expiry("Board", m.getBoardName() == null ? "Board certification" : m.getBoardName(), m.getBoardExpiresOn(), null);
		}
		for (Map<String, Object> c : m.getCredentialsJson() == null ? List.<Map<String, Object>>of() : m.getCredentialsJson()) {
			LocalDate exp = date(c.get("expiresOn"));
			if (exp != null) {
				Object label = c.get("label") != null ? c.get("label") : c.get("type");
				t.expiry("Credential", label == null ? "Credential" : String.valueOf(label), exp, c.get("number") == null ? null : String.valueOf(c.get("number")));
			}
		}

		// Documents with an expiration date: only the newest copy of each document type counts,
		// so an old copy that was replaced by a renewal does not show as expired.
		Map<String, LocalDate> docExpiry = new java.util.TreeMap<>();
		Set<String> onFile = new java.util.HashSet<>();
		for (OpsFile f : files) {
			onFile.add(f.getDocType());
			if (f.getExpiresOn() == null) {
				continue;
			}
			String type = f.getDocType() == null || f.getDocType().isBlank() ? f.getName() : f.getDocType();
			docExpiry.merge(type, f.getExpiresOn(), (a, b) -> a.isAfter(b) ? a : b);
		}
		docExpiry.forEach((type, exp) -> t.expiry("Document", type, exp, null));
		for (String type : RequiredDocuments.of(m)) {
			if (!onFile.contains(type)) {
				t.missing("Document", type + " not on file");
			} else if (!docExpiry.containsKey(type)) {
				t.ok();
			}
		}

		// Kept in the application file. A paper on file, from before, counts too.
		t.done("Application", "Work history not complete", history.work() || onFile.contains("Work history and gap explanation"));
		t.done("Application", "Peer references not complete", history.references() || onFile.contains("Peer references"));

		// Payers. Each enrollment counts once in readiness (payerTotal); its open items are listed but not counted again.
		int approved = 0;
		int payersReady = 0;
		for (PayerEnrollment e : enrollments) {
			Payer p = payers.get(e.getPayerId());
			String payer = payerLabel(e, p, enrollments);
			if ("Approved".equals(e.getStatus())) {
				approved++;
				if (e.getRecredDue() == null || t.flag("Payer", payer + " re-credentialing", e.getRecredDue())) {
					payersReady++;
				}
				continue;
			}
			PayerProblem problem = problem(e, p, today);
			if (problem != null) {
				switch (problem) {
					case DENIED -> t.list("Payer", payer + ": application denied", "ACTION", null);
					case INFO_REQUESTED -> t.list("Payer", payer + ": more information requested", "ACTION", e.getFollowUpOn());
					case FOLLOW_UP_LATE -> t.list("Payer", payer + ": follow-up overdue", "ACTION", e.getFollowUpOn());
					case SLOW -> t.list("Payer", payer + ": waiting longer than usual", "ACTION", e.getSubmittedOn().plusDays(p.getTypicalDays()));
				}
			}
		}
		int payerTotal = (int) enrollments.stream().filter(e -> !CLOSED_ENROLLMENT.contains(e.getStatus())).count();
		boolean enrolling = enrollments.stream().anyMatch(e -> UNFINISHED_ENROLLMENT.contains(e.getStatus()));

		// Hospital privileges. Each privilege counts once in readiness; applications still in process do not count either way.
		int granted = 0;
		int privilegesReady = 0;
		int privilegesCounted = 0;
		for (Privilege p : privileges) {
			Facility f = facilities.get(p.getFacilityId());
			String fac = f == null ? "Facility" : f.getName();
			boolean temporary = "Temporary privileges".equals(p.getStatus());
			if ("Granted".equals(p.getStatus()) || temporary) {
				granted++;
				privilegesCounted++;
				String label = fac + (temporary ? " temporary privileges end" : " reappointment");
				if (p.getReappointDue() == null) {
					t.list("Privileges", label + " date not set", "MISSING", null);
				} else if (t.flag("Privileges", label, p.getReappointDue())) {
					privilegesReady++;
				}
				if (p.getOppeDue() != null) {
					t.flag("Privileges", fac + " OPPE review", p.getOppeDue());
				}
			} else if ("Denied".equals(p.getStatus())) {
				privilegesCounted++;
				t.list("Privileges", fac + ": privileges denied", "ACTION", null);
			} else if (!OPEN_PRIVILEGE.contains(p.getStatus()) && !"Resigned / inactive".equals(p.getStatus())) {
				privilegesCounted++;
			}
			if (p.getFppeDue() != null && "In progress".equals(p.getFppeStatus())) {
				t.flag("Privileges", fac + " FPPE", p.getFppeDue());
			}
		}

		// Trackers
		double credits = 0;
		double need = 0;
		boolean malTracked = false;
		boolean hasMal = false;
		for (TrackerTab tab : tabs.values()) {
			List<TrackerRow> mine = rows.stream().filter(r -> r.getTabId().equals(tab.getId())).toList();
			if ("mal".equals(tab.getCode()) && !tab.isHidden()) {
				malTracked = true;
				hasMal = !mine.isEmpty();
			}
			Map<String, Object> goal = tab.getGoal();
			if (goal != null && goal.get("need") != null) {
				need = num(goal.get("need"));
				int years = (int) Math.max(1, num(goal.get("years")));
				String field = String.valueOf(goal.getOrDefault("field", "credits"));
				LocalDate from = today.minusYears(years);
				for (TrackerRow r : mine) {
					LocalDate done = date(r.getVals().get("done"));
					if (done == null || !done.isBefore(from)) {
						credits += num(r.getVals().get(field));
					}
				}
			}
			for (TrackerRow r : mine) {
				for (Map<String, Object> f : tab.getFields()) {
					if ("expiry".equals(f.get("type"))) {
						LocalDate d = date(r.getVals().get(String.valueOf(f.get("id"))));
						if (d != null) {
							t.expiry(tab.getName(), tab.getName() + " · " + f.get("label"), d, null);
						}
					}
				}
				if ("onb".equals(tab.getCode())) {
					LocalDate due = date(r.getVals().get("due"));
					Object status = r.getVals().get("status");
					if (due != null && due.isBefore(today) && !"Done".equals(status)) {
						t.action("Onboarding", "Onboarding: " + r.getVals().getOrDefault("task", "step") + " overdue", due);
					}
				}
			}
		}
		// Only flag malpractice when the practice tracks it (the tracker exists and is not hidden)
		if (malTracked && !hasMal) {
			t.missing("Malpractice", "Malpractice insurance not on file");
		}
		// CME: met counts as passed; short with the license renewal near is an action; short with the
		// renewal far away is still in progress and does not count either way.
		if (need > 0) {
			if (credits >= need) {
				t.ok();
			} else if (m.getLicenseExpiresOn() != null && ChronoUnit.DAYS.between(today, m.getLicenseExpiresOn()) <= 180) {
				t.action("CME", trim(need - credits) + " CME credits short", m.getLicenseExpiresOn());
			}
		}

		int denom = t.checks + payerTotal + privilegesCounted;
		int okNum = t.okCount + payersReady + privilegesReady;
		int readiness = denom == 0 ? 0 : (int) Math.round(okNum * 100.0 / denom);
		List<ComplianceItem> items = t.items.stream()
				.sorted(Comparator.comparingInt((ComplianceItem i) -> rank(i.state())).thenComparing(i -> i.days() == null ? Long.MAX_VALUE : i.days()))
				.toList();
		String status = items.stream().anyMatch(i -> !"DUE".equals(i.state())) ? "Action needed"
				: !items.isEmpty() ? "Renewal coming up" : enrolling ? "Enrollment in progress" : "Fully compliant";
		return new ProviderCompliance(m.getId(), OpsSupport.displayName(m), status, readiness, items, t.checks, t.okCount,
				approved, payerTotal, granted, privileges.size(), credits, need, m.getLicenseExpiresOn());
	}

	private static int rank(String state) {
		return switch (state) {
			case "EXPIRED" -> 0;
			case "ACTION" -> 1;
			case "MISSING" -> 2;
			default -> 3;
		};
	}

	private static String trim(double d) {
		return d == Math.floor(d) ? String.valueOf((long) d) : String.valueOf(d);
	}

	static LocalDate date(Object v) {
		if (v == null) {
			return null;
		}
		String s = String.valueOf(v).trim();
		if (s.length() < 10) {
			return null;
		}
		try {
			return LocalDate.parse(s.substring(0, 10));
		} catch (RuntimeException ex) {
			return null;
		}
	}

	static double num(Object v) {
		if (v == null) {
			return 0;
		}
		if (v instanceof Number n) {
			return n.doubleValue();
		}
		try {
			return Double.parseDouble(String.valueOf(v).trim());
		} catch (NumberFormatException ex) {
			return 0;
		}
	}

	/** Collects open items and counts the checks that passed. */
	private static final class Tally {
		final LocalDate today;
		final List<ComplianceItem> items = new ArrayList<>();
		int checks;
		int okCount;

		Tally(LocalDate today) {
			this.today = today;
		}

		void ok() {
			checks++;
			okCount++;
		}

		void missing(String kind, String label) {
			checks++;
			items.add(new ComplianceItem(kind, label, "MISSING", null, null, null));
		}

		void done(String kind, String label, boolean done) {
			if (done) {
				ok();
			} else {
				missing(kind, label);
			}
		}

		void action(String kind, String label, LocalDate due) {
			checks++;
			Long days = due == null ? null : ChronoUnit.DAYS.between(today, due);
			items.add(new ComplianceItem(kind, label, "ACTION", due, days, null));
		}

		/** Lists an open item without counting it as a check (used where readiness counts the record elsewhere). */
		void list(String kind, String label, String state, LocalDate due) {
			Long days = due == null ? null : ChronoUnit.DAYS.between(today, due);
			items.add(new ComplianceItem(kind, label, state, due, days, null));
		}

		/** Lists an expired or soon-due date without counting it; returns true when the date has not passed. */
		boolean flag(String kind, String label, LocalDate exp) {
			long days = ChronoUnit.DAYS.between(today, exp);
			if (days < 0) {
				items.add(new ComplianceItem(kind, label, "EXPIRED", exp, days, null));
				return false;
			}
			if (days <= DUE_WINDOW_DAYS) {
				items.add(new ComplianceItem(kind, label, "DUE", exp, days, null));
			}
			return true;
		}

		void expiry(String kind, String label, LocalDate exp, String detail) {
			expiry(kind, label, exp, detail, DUE_WINDOW_DAYS);
		}

		void expiry(String kind, String label, LocalDate exp, String detail, int window) {
			if (exp == null) {
				// A record on file without an expiration date cannot be shown as current
				missing(kind, label + " expiration date not set");
				return;
			}
			checks++;
			long days = ChronoUnit.DAYS.between(today, exp);
			if (days < 0) {
				items.add(new ComplianceItem(kind, label, "EXPIRED", exp, days, detail));
			} else if (days <= window) {
				items.add(new ComplianceItem(kind, label, "DUE", exp, days, detail));
				okCount++;
			} else {
				okCount++;
			}
		}
	}
}
