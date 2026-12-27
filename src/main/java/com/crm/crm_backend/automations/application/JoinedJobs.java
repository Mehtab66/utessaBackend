package com.crm.crm_backend.automations.application;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.automations.application.AutomationStore.Person;
import com.crm.crm_backend.automations.application.AutomationStore.Practice;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;
import com.crm.crm_backend.operations.application.BillingCheck;
import com.crm.crm_backend.operations.application.BillingCheck.NotInNetwork;
import com.crm.crm_backend.operations.application.ComplianceService;
import com.crm.crm_backend.operations.application.OpsSupport;
import com.crm.crm_backend.operations.domain.EmploymentStatus;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;

import jakarta.persistence.EntityManager;

/** Jobs that need two modules. They run only while the practice has both. */
@Component
public class JoinedJobs {

	private static final int SCHEDULE_DAYS = 7;
	/** A one-day request with fewer hours than this is time off for part of the day. */
	private static final BigDecimal FULL_DAY = BigDecimal.valueOf(8);
	private static final DateTimeFormatter DATE = OperationsReminders.DATE;
	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEEE, MMMM d", Locale.US);

	private final AutomationStore store;
	private final AutomationMessages messages;
	private final ComplianceService compliance;
	private final StaffMemberRepository staff;
	private final JdbcTemplate jdbc;
	private final EntityManager em;
	private final BillingCheck billing;

	public JoinedJobs(AutomationStore store, AutomationMessages messages, ComplianceService compliance, StaffMemberRepository staff, JdbcTemplate jdbc,
			EntityManager em, BillingCheck billing) {
		this.store = store;
		this.messages = messages;
		this.compliance = compliance;
		this.staff = staff;
		this.jdbc = jdbc;
		this.em = em;
		this.billing = billing;
	}

	/* ── Expiring credential becomes a task ─────────────────────────── */

	@ScheduledJob(key = "credential-tasks", name = "Expiring credentials become tasks", group = "Joined modules", every = "600000",
			about = "Operations + Projects. At 7:00 in each practice's time: one task for each credential that is expired or due within 90 days.")
	public void credentialTasks() {
		credentialTasks(Instant.now());
	}

	void credentialTasks(Instant now) {
		store.daily(Automation.CREDENTIAL_TASKS, 7, false, now, this::credentialTasks);
	}

	private void credentialTasks(Practice practice, LocalDate today) {
		UUID org = practice.id();
		if (taskProjectOwner(org) == null) {
			return;
		}
		List<ComplianceService.Checked> providers = compliance.check(org, today);
		int before = tasks(org);
		Set<String> due = compliance.mirrorDueItemsToProjects(org, providers);
		em.flush();
		JobRun.ok(tasks(org) - before);

		// No longer due: say so on the open task, once. Utessa never closes it.
		Map<String, StaffMember> byId = providers.stream().map(ComplianceService.Checked::provider)
				.collect(Collectors.toMap(m -> m.getId().toString(), m -> m));
		jdbc.query("SELECT id, source_key FROM pm_tasks WHERE organization_id = ? AND completed_at IS NULL AND deleted_at IS NULL AND starts_with(source_key, ?)", rs -> {
			String key = rs.getString("source_key");
			UUID task = rs.getObject("id", UUID.class);
			String[] parts = key.substring(ComplianceService.TASK_KEY.length()).split(":", 3);
			StaffMember provider = byId.get(parts[0]);
			if (due.contains(key) || provider == null || !store.first(org, "credtask:" + task)) {
				return;
			}
			String note = renewed(provider, parts[1], key.substring(key.length() - 10))
					? "Renewed on " + DATE.format(today) + ", please close."
					: "No longer due in Operations since " + DATE.format(today) + ". Please close this task if it is done.";
			jdbc.update("INSERT INTO pm_comments (id, organization_id, task_id, body, created_at, updated_at) VALUES (?, ?, ?, ?, NOW(), NOW())",
					UUID.randomUUID(), org, task, note);
		}, org, ComplianceService.TASK_KEY);
	}

	/** The provider's record has a later date than the one the task was made for. */
	private static boolean renewed(StaffMember m, String kind, String oldDate) {
		LocalDate now = switch (kind) {
			case "License" -> m.getLicenseExpiresOn();
			case "DEA" -> m.getDeaExpiresOn();
			case "Board" -> m.getBoardExpiresOn();
			default -> null;
		};
		return now != null && now.toString().compareTo(oldDate) > 0;
	}

	private int tasks(UUID org) {
		return jdbc.queryForObject("SELECT COUNT(*) FROM pm_tasks WHERE organization_id = ? AND starts_with(source_key, ?)", Integer.class, org, ComplianceService.TASK_KEY);
	}

	/** The owner of the project that Projects settings chose for Operations tasks, or null when nothing is chosen. */
	public String taskProjectOwner(UUID org) {
		return jdbc.queryForList("""
				SELECT COALESCE(u.full_name, 'Project owner') FROM pm_settings s JOIN pm_projects p ON p.id = s.auto_project_id AND p.organization_id = s.organization_id
				LEFT JOIN users u ON u.id = p.owner_user_id
				WHERE s.organization_id = ? AND s.auto_from_ops AND p.deleted_at IS NULL AND p.status <> 'ARCHIVED'
				""", String.class, org).stream().findFirst().orElse(null);
	}

	/* ── Expired credential on the schedule ─────────────────────────── */

	@ScheduledJob(key = "expired-on-schedule", name = "Expired license on the schedule", group = "Joined modules", every = "600000",
			about = "Operations + Time Clock. At 7:15 in each practice's time: warns about shifts in the next 7 days without a valid license or DEA.")
	public void expiredOnSchedule() {
		expiredOnSchedule(Instant.now());
	}

	void expiredOnSchedule(Instant now) {
		store.daily(Automation.EXPIRED_ON_SCHEDULE, LocalTime.of(7, 15), false, now, (practice, today) -> expiredOnSchedule(practice, today, now));
	}

	private void expiredOnSchedule(Practice practice, LocalDate today, Instant now) {
		UUID org = practice.id();
		Map<UUID, Set<LocalDate>> shifts = new HashMap<>();
		jdbc.query("SELECT user_id, starts_at FROM tc_schedule_shifts WHERE organization_id = ? AND ends_at > ? AND starts_at < ?", rs -> {
			shifts.computeIfAbsent(rs.getObject("user_id", UUID.class), k -> new TreeSet<>())
					.add(rs.getTimestamp("starts_at").toInstant().atZone(practice.zone()).toLocalDate());
		}, org, Timestamp.from(now), Timestamp.from(now.plus(Duration.ofDays(SCHEDULE_DAYS))));
		for (StaffMember m : staff.findByOrganizationIdAndProviderOrderByLastNameAscFirstNameAsc(org, true)) {
			if (m.getStatus() == EmploymentStatus.INACTIVE || m.getUserId() == null || !shifts.containsKey(m.getUserId())) {
				continue;
			}
			Set<LocalDate> days = new TreeSet<>();
			List<String> what = new ArrayList<>();
			List<String> lines = new ArrayList<>();
			boolean past = false;
			Map<String, LocalDate> dates = new java.util.LinkedHashMap<>();
			dates.put("state license", m.getLicenseExpiresOn());
			dates.put("DEA registration", m.getDeaExpiresOn());
			for (var d : dates.entrySet()) {
				LocalDate end = d.getValue();
				// Valid on the day it expires.
				List<LocalDate> without = end == null ? List.of() : shifts.get(m.getUserId()).stream().filter(day -> day.isAfter(end)).toList();
				if (without.isEmpty()) {
					continue;
				}
				boolean expired = end.isBefore(today);
				past |= expired;
				days.addAll(without);
				what.add(d.getKey());
				lines.add(d.getKey() + (expired ? " expired on " : " expires on ") + DATE.format(end));
			}
			if (what.isEmpty()) {
				continue;
			}
			String name = OpsSupport.displayName(m);
			String title = past ? name + " is scheduled with an expired " + String.join(" and ", what)
					: name + " is scheduled after their " + String.join(" and ", what) + (what.size() == 1 ? " expires" : " expire");
			String body = name + "'s " + String.join(", and their ", lines) + ". They are scheduled on "
					+ days.stream().map(DAY::format).collect(Collectors.joining("; ")) + ". Check with them before the shift, or give the shift to someone else.";
			tell(org, Automation.EXPIRED_ON_SCHEDULE, title, body, "Open schedule", "/app/timeclock/schedule", true);
		}
	}

	/* ── Time off with visits booked ────────────────────────────────── */

	private record Away(UUID id, UUID userId, String name, LocalDate from, LocalDate to, BigDecimal hours) {
	}

	private record Visit(UUID id, String provider, UUID assigned) {
	}

	@ScheduledJob(key = "visits-time-off", name = "Visits booked during time off", group = "Joined modules", every = "3600000",
			about = "Time Clock + Patient Access. Every hour: warns when visits are booked on days a provider has approved time off.")
	public void visitsDuringTimeOff() {
		visitsDuringTimeOff(Instant.now());
	}

	void visitsDuringTimeOff(Instant now) {
		store.each(Automation.VISITS_TIME_OFF, now, (practice, today) -> visitsDuringTimeOff(practice, today, now));
	}

	private void visitsDuringTimeOff(Practice practice, LocalDate today, Instant now) {
		UUID org = practice.id();
		List<Away> away = jdbc.query("""
				SELECT r.id, r.user_id, u.full_name, r.start_date, r.end_date, r.hours FROM tc_pto_requests r JOIN users u ON u.id = r.user_id
				JOIN memberships m ON m.user_id = r.user_id AND m.organization_id = r.organization_id
				WHERE r.organization_id = ? AND r.status = 'APPROVED' AND r.end_date >= ? ORDER BY r.start_date, r.id
				""", (rs, i) -> new Away(rs.getObject("id", UUID.class), rs.getObject("user_id", UUID.class), rs.getString("full_name"),
				rs.getObject("start_date", LocalDate.class), rs.getObject("end_date", LocalDate.class), rs.getBigDecimal("hours")), org, java.sql.Date.valueOf(today));
		if (away.isEmpty()) {
			return;
		}
		Map<UUID, List<String>> staffNames = staff.findByOrganizationIdAndProviderOrderByLastNameAscFirstNameAsc(org, true).stream().filter(m -> m.getUserId() != null)
				.collect(Collectors.groupingBy(StaffMember::getUserId, Collectors.mapping(OpsSupport::displayName, Collectors.toList())));
		for (Away a : away) {
			Set<String> names = new LinkedHashSet<>(staffNames.getOrDefault(a.userId(), List.of()));
			String shown = names.isEmpty() ? a.name() : names.iterator().next();
			names.add(a.name());
			Set<String> same = names.stream().map(JoinedJobs::plain).collect(Collectors.toSet());
			Instant from = a.from().atStartOfDay(practice.zone()).toInstant();
			List<Visit> visits = jdbc.query("""
					SELECT id, provider_name, assigned_user_id FROM crm_appointments a
					WHERE organization_id = ? AND status IN ('SCHEDULED', 'CONFIRMED') AND starts_at >= ? AND starts_at < ?
					  AND NOT EXISTS (SELECT 1 FROM crm_sample_records s WHERE s.organization_id = a.organization_id AND s.entity_id IN (a.id, a.patient_id))
					""", (rs, i) -> new Visit(rs.getObject("id", UUID.class), rs.getString("provider_name"), rs.getObject("assigned_user_id", UUID.class)),
					org, Timestamp.from(from.isBefore(now) ? now : from), Timestamp.from(a.to().plusDays(1).atStartOfDay(practice.zone()).toInstant()))
					.stream().filter(v -> v.provider() == null || v.provider().isBlank() ? a.userId().equals(v.assigned()) : same.contains(plain(v.provider()))).toList();
			boolean news = false;
			for (Visit v : visits) {
				news |= store.first(org, "away:" + a.id() + ":" + v.id());
			}
			if (news) {
				tellAway(org, a, shown, visits.size());
			}
		}
	}

	private void tellAway(UUID org, Away a, String name, int count) {
		String visits = count == 1 ? "1 visit is" : count + " visits are";
		boolean oneDay = a.from().equals(a.to());
		String title;
		String body;
		if (oneDay && a.hours().compareTo(FULL_DAY) < 0) {
			// Time off has hours but no clock times, so Utessa can't say which visits clash.
			title = visits + " booked on a day " + name + " is partly away";
			body = name + " is off for " + a.hours().stripTrailingZeros().toPlainString() + (a.hours().compareTo(BigDecimal.ONE) == 0 ? " hour" : " hours") + " on "
					+ DATE.format(a.from()) + ". " + visits + " booked on that day. Check if the times overlap.";
		} else {
			title = visits + " booked while " + name + " is away";
			body = name + " is off " + (oneDay ? "on " + DATE.format(a.from()) : DATE.format(a.from()) + " to " + DATE.format(a.to())) + ". " + visits + " booked on "
					+ (oneDay ? "that day" : "those days") + ". Move " + (count == 1 ? "it" : "them") + " or choose another provider.";
		}
		tell(org, Automation.VISITS_TIME_OFF, title, body, "Open appointments", "/app/crm/appointments", false);
	}

	/* ── Booked with a provider who is not in network ───────────────── */

	@ScheduledJob(key = "visits-not-in-network", name = "Booked visits not in network", group = "Joined modules", every = "600000",
			about = "Operations + Patient Access. Every 10 minutes: tells once when a denied or ended payer approval affects booked visits.")
	public void visitsNotInNetwork() {
		visitsNotInNetwork(Instant.now());
	}

	void visitsNotInNetwork(Instant now) {
		store.each(Automation.VISITS_NOT_IN_NETWORK, now, (practice, today) -> visitsNotInNetwork(practice, now));
	}

	private void visitsNotInNetwork(Practice practice, Instant now) {
		UUID org = practice.id();
		BillingCheck.Affected affected = billing.notInNetwork(org, now, practice.zone());
		// Open or approved again: forgotten, so a later denial is news
		store.forget(org, "network:", affected.closed().stream().map(k -> "network:" + k).collect(Collectors.toSet()));
		List<NotInNetwork> news = affected.list().stream().filter(n -> store.first(org, "network:" + n.providerId() + ":" + n.payerId())).toList();
		if (news.isEmpty()) {
			return;
		}
		Map<UUID, Person> canOpen = store.people(org, Automation.VISITS_NOT_IN_NETWORK).stream().collect(Collectors.toMap(Person::userId, p -> p));
		Map<Person, List<NotInNetwork>> byPerson = new LinkedHashMap<>();
		for (NotInNetwork n : news) {
			for (Person to : canOpen.containsKey(n.ownerUserId()) ? List.of(canOpen.get(n.ownerUserId())) : store.recipients(org, Automation.VISITS_NOT_IN_NETWORK)) {
				byPerson.computeIfAbsent(to, k -> new ArrayList<>()).add(n);
			}
		}
		byPerson.forEach((to, list) -> {
			int visits = list.stream().mapToInt(NotInNetwork::visits).sum();
			LocalDate first = list.stream().map(NotInNetwork::first).min(LocalDate::compareTo).orElseThrow();
			String count = visits == 1 ? "1 booked visit is" : visits + " booked visits are";
			String title = list.size() == 1 ? count + " affected: " + list.get(0).provider() + " is not in network with " + list.get(0).payer()
					: count + " with a provider who is not in network";
			String body = list.stream().map(n -> n.provider() + " is not in network with " + n.payer() + ": " + (n.visits() == 1 ? "1 booked visit, on " : n.visits() + " booked visits, the first on ")
					+ DATE.format(n.first()) + ".").collect(Collectors.joining("\n"))
					+ "\n\nChoose another provider for " + (visits == 1 ? "this visit" : "these visits") + ", or talk to the patient" + (visits == 1 ? "" : "s") + " before the visit.";
			boolean mayOpenVisits = store.permissions(org, to.userId()).contains("appointments");
			String path = mayOpenVisits ? "/app/crm/appointments?billing=RED&from=" + first : "/app/providers/payers";
			messages.alert(org, Automation.VISITS_NOT_IN_NETWORK, to.userId(), title, body, path, true, false);
			messages.email(org, Automation.VISITS_NOT_IN_NETWORK, to, title, "Hi " + to.firstName() + ",\n\n" + body + OperationsReminders.SIGNATURE,
					mayOpenVisits ? "Open appointments" : "Open credentialing", path);
			JobRun.ok(1);
		});
	}

	private static String plain(String name) {
		return name.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
	}

	private void tell(UUID org, Automation a, String title, String body, String button, String path, boolean urgent) {
		for (Person to : store.recipients(org, a)) {
			messages.alert(org, a, to.userId(), title, body, path, urgent, false);
			messages.email(org, a, to, title, "Hi " + to.firstName() + ",\n\n" + body + OperationsReminders.SIGNATURE, button, path);
			JobRun.ok(1);
		}
	}
}
