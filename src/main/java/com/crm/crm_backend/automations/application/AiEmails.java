package com.crm.crm_backend.automations.application;

import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.automations.application.AutomationStore.Person;
import com.crm.crm_backend.automations.application.AutomationStore.Practice;
import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.crm.domain.Referral;
import com.crm.crm_backend.crm.infrastructure.FaxRepository;
import com.crm.crm_backend.crm.infrastructure.ReferralRepository;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;
import com.crm.crm_backend.operations.application.ComplianceService;
import com.crm.crm_backend.tools.application.AiClient;
import com.crm.crm_backend.tools.application.AiJobs;

/**
 * The morning summary and the weekly review. Utessa counts; the AI sees only the counts and writes one sentence.
 * A sentence with a number that is not ours is thrown away.
 */
@Component
public class AiEmails {

	/** The model thinks before it answers, and that counts too. */
	private static final int MAX_TOKENS = 4000;
	private static final int MAX_SENTENCE = 220;
	private static final int WEEKS_BEFORE = 4;
	private static final int MAX_CHANGES = 5;
	private static final String RULES = """
			You help the manager of a US medical practice. You see only totals, never patients. Write in simple English. \
			Answer with one sentence of at most 25 words and nothing else: no greeting, no list, no quotes, no links. \
			Write numbers as digits and use only numbers from the totals. Don't invent causes or facts, and give no medical, \
			legal or staff discipline advice.""";
	private static final String START_WITH = """
			These things wait for the practice today:
			%s
			Which one should the manager start with, and why? Finish this sentence: "Start with: ..." Write only the part after the colon.""";
	private static final String TRY = """
			This changed at the practice last week, compared with the 4 weeks before:
			%s
			Suggest one small thing the manager could check or try this week. Finish this sentence: "You could try: ..." Write only the part after the colon.""";
	private static final Pattern NUMBER = Pattern.compile("\\d+(?:\\.\\d+)?");
	private static final Pattern NOT_ALLOWED = Pattern.compile("https?:|www\\.|@|[{}<>\\n]|\\b(two|three|four|five|six|seven|eight|nine|ten|dozen|twenty|hundred)\\b",
			Pattern.CASE_INSENSITIVE);

	private final AutomationStore store;
	private final AutomationMessages messages;
	private final ComplianceService compliance;
	private final ReferralRepository referrals;
	private final FaxRepository faxes;
	private final JdbcTemplate jdbc;
	private final AiClient ai;
	private final AiJobs jobs;

	public AiEmails(AutomationStore store, AutomationMessages messages, ComplianceService compliance, ReferralRepository referrals, FaxRepository faxes,
			JdbcTemplate jdbc, AiClient ai, AiJobs jobs) {
		this.store = store;
		this.messages = messages;
		this.compliance = compliance;
		this.referrals = referrals;
		this.faxes = faxes;
		this.jdbc = jdbc;
		this.ai = ai;
		this.jobs = jobs;
	}

	private record Mail(Person to, String subject, String body, String button, String path) {
	}

	private void send(UUID org, Automation a, List<Mail> mails) {
		store.finish(org, a, () -> mails.forEach(m -> messages.email(org, a, m.to(), m.subject(), m.body(), m.button(), m.path())));
		JobRun.ok(mails.size());
	}

	/* ── Morning summary ────────────────────────────────────────────── */

	@ScheduledJob(key = "morning-summary", name = "Morning summary", group = "AI", every = "600000",
			about = "Weekdays at 7:00 in each practice's time: one email with what needs attention today. AI writes only the “Start with” line.")
	public void morning() {
		morning(Instant.now());
	}

	void morning(Instant now) {
		Automation a = Automation.MORNING_SUMMARY;
		store.daily(a, 7, true, now, (p, today) -> store.due(p.id(), a, today, now));
		store.drafts(a, now, this::morning);
	}

	/** One number, and the page a person must be able to open to see it. {@code waits} is false for the visits of today. */
	private record Count(BillingModule module, String permission, String text, String forAi, boolean waits) {
	}

	private boolean morning(Practice practice, LocalDate today, boolean lastTry) {
		UUID org = practice.id();
		List<Count> all = counts(practice, today);
		// People who may see the same numbers get the same sentence, and nobody reads about a page they can't open
		Map<List<Count>, String> sentences = new HashMap<>();
		List<Mail> mails = new ArrayList<>();
		for (Person to : store.recipients(org, Automation.MORNING_SUMMARY)) {
			Set<String> may = store.permissions(org, to.userId());
			List<Count> mine = all.stream().filter(c -> may.contains(c.permission())).toList();
			List<Count> waiting = mine.stream().filter(Count::waits).toList();
			if (waiting.isEmpty()) {
				continue;
			}
			String start = sentences.computeIfAbsent(waiting, w -> {
				String s = sentence(org, START_WITH, w.stream().map(c -> "- " + c.forAi()).toList());
				return s == null ? "" : s;
			});
			Map<BillingModule, List<String>> lines = new LinkedHashMap<>();
			mine.forEach(c -> lines.computeIfAbsent(c.module(), m -> new ArrayList<>()).add(c.text()));
			long things = waiting.stream().map(Count::module).distinct().count();
			StringBuilder body = new StringBuilder("Good morning " + to.firstName() + ",\n\n");
			if (!start.isEmpty()) {
				body.append("Start with: ").append(start).append("\n\n");
			}
			lines.forEach((m, texts) -> body.append(m.label()).append(": ").append(String.join(", ", texts)).append('\n'));
			if (!start.isEmpty()) {
				body.append("\nThe “Start with” line was written by AI. Please check before acting.\n");
			}
			mails.add(new Mail(to, "Your day at " + practice.name() + ": " + (things == 1 ? "1 thing needs you" : things + " things need you"),
					body.toString().stripTrailing() + OperationsReminders.SIGNATURE, "Open Utessa", "/app"));
		}
		send(org, Automation.MORNING_SUMMARY, mails);
		return true;
	}

	private List<Count> counts(Practice practice, LocalDate today) {
		UUID org = practice.id();
		List<Count> out = new ArrayList<>();
		if (store.moduleOn(org, BillingModule.CRM)) {
			Set<UUID> samples = new HashSet<>(jdbc.queryForList("SELECT entity_id FROM crm_sample_records WHERE organization_id = ?", UUID.class, org));
			int visits = number("""
					SELECT COUNT(*) FROM crm_appointments v WHERE v.organization_id = ? AND v.starts_at >= ? AND v.starts_at < ?
					AND v.status IN ('SCHEDULED', 'CONFIRMED', 'CHECKED_IN') AND NOT EXISTS (
					  SELECT 1 FROM crm_sample_records s WHERE s.organization_id = v.organization_id AND s.entity_id IN (v.id, v.patient_id))
					""", org, start(today, practice.zone()), start(today.plusDays(1), practice.zone()));
			add(out, BillingModule.CRM, "appointments", visits, "visit today", "visits today", "", false);
			List<Referral> late = referrals.findByOrganizationIdOrderByReceivedOnDescCreatedAtDesc(org).stream()
					.filter(r -> r.isOpen() && r.getDueOn() != null && r.getDueOn().isBefore(today) && !samples.contains(r.getId()) && !samples.contains(r.getPatientId()))
					.toList();
			long days = late.stream().mapToLong(r -> ChronoUnit.DAYS.between(r.getDueOn(), today)).max().orElse(0);
			add(out, BillingModule.CRM, "referrals", late.size(), "referral late", "referrals late", " (up to " + days + (days == 1 ? " day" : " days") + " past the due date)", true);
			add(out, BillingModule.CRM, "referrals", (int) faxes.countByOrganizationIdAndDirectionAndStatus(org, "IN", "RECEIVED"), "new fax", "new faxes",
					" that nobody sorted yet", true);
		}
		if (store.moduleOn(org, BillingModule.OPERATIONS)) {
			List<Integer> due = compliance.check(org, today).stream().flatMap(c -> c.result().openItems().stream())
					.filter(i -> i.dueOn() != null && ("EXPIRED".equals(i.state()) || "DUE".equals(i.state())) && i.days() <= 7).map(i -> i.days().intValue()).toList();
			add(out, BillingModule.OPERATIONS, "creds", (int) due.stream().filter(d -> d < 0).count(), "license or credential has expired", "licenses and credentials have expired", "", true);
			add(out, BillingModule.OPERATIONS, "creds", (int) due.stream().filter(d -> d >= 0).count(), "license or credential expires this week",
					"licenses and credentials expire this week", "", true);
		}
		if (store.moduleOn(org, BillingModule.TIME_CLOCK)) {
			add(out, BillingModule.TIME_CLOCK, "tcadmin", number("SELECT COUNT(*) FROM tc_pto_requests WHERE organization_id = ? AND status = 'PENDING'", org),
					"time off request is waiting", "time off requests are waiting", "", true);
		}
		if (store.moduleOn(org, BillingModule.PROJECTS)) {
			add(out, BillingModule.PROJECTS, "projects", number("""
					SELECT COUNT(*) FROM pm_tasks t JOIN pm_projects p ON p.id = t.project_id WHERE t.organization_id = ? AND t.due_date = ?
					AND t.completed_at IS NULL AND t.deleted_at IS NULL AND p.deleted_at IS NULL AND p.archived_at IS NULL
					""", org, today), "task is due today", "tasks are due today", "", true);
		}
		return out;
	}

	private static void add(List<Count> out, BillingModule module, String permission, int n, String one, String many, String forAi, boolean waits) {
		if (n > 0) {
			String text = n + " " + (n == 1 ? one : many);
			out.add(new Count(module, permission, text, text + forAi, waits));
		}
	}

	private int number(String sql, Object... args) {
		return jdbc.queryForObject(sql, Integer.class, args);
	}

	private static Timestamp start(LocalDate day, ZoneId zone) {
		return Timestamp.from(day.atStartOfDay(zone).toInstant());
	}

	/* ── Weekly review ──────────────────────────────────────────────── */

	@ScheduledJob(key = "weekly-review", name = "Weekly review", group = "AI", every = "600000",
			about = "Mondays at 8:00 in each practice's time: compares last week with the 4 weeks before and emails the owner the important changes. Needs AI.")
	public void weekly() {
		weekly(Instant.now());
	}

	void weekly(Instant now) {
		Automation a = Automation.WEEKLY_REVIEW;
		store.daily(a, 8, true, now, (p, today) -> {
			if (today.getDayOfWeek() == DayOfWeek.MONDAY) {
				store.due(p.id(), a, today, now);
			}
		});
		store.drafts(a, now, this::weekly);
	}

	private boolean weekly(Practice practice, LocalDate monday, boolean lastTry) {
		UUID org = practice.id();
		if (!ai.status(org).ready()) {
			return true;
		}
		List<String> changes = changes(practice, monday);
		if (changes.isEmpty()) {
			return true;
		}
		if (!jobs.take(org)) {
			return true;
		}
		String idea = ask(org, TRY, changes.stream().map(c -> "- " + c).toList());
		if (idea == null && !lastTry) {
			return false;
		}
		String body = "What changed:\n• " + String.join("\n• ", changes) + (idea == null ? "" : "\n\nYou could try: " + idea
				+ "\n\nThe “You could try” line was written by AI from your totals. No patient names were used.") + OperationsReminders.SIGNATURE;
		boolean reports = store.moduleOn(org, BillingModule.CRM);
		send(org, Automation.WEEKLY_REVIEW, store.recipients(org, Automation.WEEKLY_REVIEW).stream().map(to -> new Mail(to, "Last week at " + practice.name(),
				"Hi " + to.firstName() + ",\n\n" + body, reports ? "Open reports" : "Open Utessa", reports ? "/app/crm/referral-reports" : "/app")).toList());
		return true;
	}

	/** What is counted each week: {@code at} is when it happened, {@code counts} which rows count, {@code from} all rows that show the page is in use. */
	private enum Metric {
		REFERRALS(BillingModule.CRM, "New referrals", "crm_referrals x WHERE x.direction <> 'OUTBOUND' AND " + notSample("x.id, x.patient_id"), "x.created_at", "TRUE"),
		CALLS(BillingModule.CRM, "Missed calls", "crm_rc_calls x WHERE x.direction = 'INBOUND'", "x.started_at", "x.missed"),
		VISITS(BillingModule.CRM, "Missed visits", "crm_appointments x WHERE " + notSample("x.id, x.patient_id"), "x.starts_at", "x.status = 'NO_SHOW'"),
		LATE(BillingModule.TIME_CLOCK, "Late arrivals", "tc_attendance_events x WHERE NOT x.excused", "((x.occurred_on + TIME '12:00') AT TIME ZONE 'America/New_York')", "x.kind = 'LATE'"),
		TASKS(BillingModule.PROJECTS, "Finished tasks", "pm_tasks x WHERE x.completed_at IS NOT NULL AND x.deleted_at IS NULL", "x.completed_at", "TRUE");

		private final BillingModule module;
		private final String label;
		private final String sql;

		Metric(BillingModule module, String label, String from, String at, String counts) {
			this.module = module;
			this.label = label;
			// Parameters: last week from and to, last week from and to, the 4 weeks from and to, practice
			this.sql = "SELECT COUNT(*) FILTER (WHERE " + counts + " AND " + at + " >= ? AND " + at + " < ?) AS last, "
					+ "COUNT(*) FILTER (WHERE " + at + " >= ? AND " + at + " < ?) AS seen, "
					+ "COUNT(*) FILTER (WHERE " + counts + " AND " + at + " >= ? AND " + at + " < ?) AS before, MIN(" + at + ") AS first FROM " + from
					+ " AND x.organization_id = ?";
		}

		private static String notSample(String ids) {
			return "NOT EXISTS (SELECT 1 FROM crm_sample_records s WHERE s.organization_id = x.organization_id AND s.entity_id IN (" + ids + "))";
		}
	}

	private List<String> changes(Practice practice, LocalDate monday) {
		UUID org = practice.id();
		Timestamp end = start(monday, practice.zone());
		Timestamp last = start(monday.minusWeeks(1), practice.zone());
		Timestamp first = start(monday.minusWeeks(1 + WEEKS_BEFORE), practice.zone());
		if (jdbc.queryForObject("SELECT created_at FROM organizations WHERE id = ?", Timestamp.class, org).after(first)) {
			return List.of();
		}
		// Something that began later than the first of the 5 weeks can't be compared yet
		Timestamp startedBy = start(monday.minusWeeks(WEEKS_BEFORE), practice.zone());
		List<String> out = new ArrayList<>();
		if (store.moduleOn(org, BillingModule.CRM)) {
			String days = daysToSchedule(org, first, last, end);
			if (days != null) {
				out.add(days);
			}
		}
		for (Metric m : Metric.values()) {
			if (!store.moduleOn(org, m.module)) {
				continue;
			}
			String line = jdbc.queryForObject(m.sql, (rs, i) -> {
				int now = rs.getInt("last");
				int before = (int) Math.round(rs.getInt("before") / (double) WEEKS_BEFORE);
				Timestamp began = rs.getTimestamp("first");
				boolean known = began != null && began.before(startedBy) && rs.getInt("seen") > 0;
				return known && important(now, before) ? m.label + " went " + (now > before ? "up" : "down") + " from " + before + " to " + now + "." : null;
			}, last, end, last, end, first, last, org);
			if (line != null && out.size() < MAX_CHANGES) {
				out.add(line);
			}
		}
		return out;
	}

	/** At least 3 more or fewer, and at least a quarter. */
	private static boolean important(int now, int before) {
		int change = Math.abs(now - before);
		return change >= 3 && change * 4 >= before;
	}

	/** From the day an incoming referral arrived to the day its first visit was booked. Needs 3 bookings on both sides. */
	private String daysToSchedule(UUID org, Timestamp first, Timestamp last, Timestamp end) {
		return jdbc.queryForObject("""
				WITH booked AS (
				  SELECT r.created_at, MIN(e.created_at) AS at FROM crm_referrals r
				  JOIN crm_referral_events e ON e.referral_id = r.id AND e.to_status = 'SCHEDULED' AND e.from_status IS NOT NULL AND e.source IS DISTINCT FROM 'UPGRADE'
				  WHERE r.organization_id = ? AND r.direction <> 'OUTBOUND' AND NOT EXISTS (
				    SELECT 1 FROM crm_sample_records s WHERE s.organization_id = r.organization_id AND s.entity_id IN (r.id, r.patient_id))
				  GROUP BY r.id, r.created_at),
				days AS (SELECT at >= ? AS last, EXTRACT(EPOCH FROM at - created_at) / 86400 AS days FROM booked WHERE at >= ? AND at < ?)
				SELECT COUNT(*) FILTER (WHERE last) AS n1, COUNT(*) FILTER (WHERE NOT last) AS n2,
				  AVG(days) FILTER (WHERE last) AS now, AVG(days) FILTER (WHERE NOT last) AS before FROM days
				""", (rs, i) -> {
			if (rs.getInt("n1") < 3 || rs.getInt("n2") < 3) {
				return null;
			}
			double now = tenth(rs.getDouble("now"));
			double before = tenth(rs.getDouble("before"));
			return Math.abs(now - before) >= 1 && Math.abs(now - before) * 4 >= before
					? "Referrals took " + days(now) + " to schedule. It was " + days(before) + " before." : null;
		}, org, last, first, end);
	}

	private static double tenth(double d) {
		return Math.round(d * 10) / 10.0;
	}

	private static String days(double d) {
		return (d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d)) + (d == 1 ? " day" : " days");
	}

	/* ── The AI's one sentence ──────────────────────────────────────── */

	/** Null without AI, when it fails, when the month is used up, or when the answer is not usable. */
	private String sentence(UUID org, String prompt, List<String> facts) {
		return jobs.take(org) ? ask(org, prompt, facts) : null;
	}

	private String ask(UUID org, String prompt, List<String> facts) {
		String totals = String.join("\n", facts);
		try {
			return check(ai.ask(org, RULES, prompt.formatted(totals), null, MAX_TOKENS), totals);
		} catch (RuntimeException ex) {
			JobRun.problem(org, ex);
			return null;
		}
	}

	static String check(String answer, String totals) {
		String s = answer.strip().replaceFirst("(?i)^(start with|you could try)\\s*:\\s*", "").replaceAll("^[\"“]+|[\"”]+$", "").strip();
		if (s.length() < 5 || s.length() > MAX_SENTENCE || NOT_ALLOWED.matcher(s).find()) {
			return null;
		}
		Set<String> ours = numbers(totals);
		return ours.containsAll(numbers(s)) ? s : null;
	}

	private static Set<String> numbers(String s) {
		Set<String> out = new HashSet<>();
		Matcher m = NUMBER.matcher(s);
		while (m.find()) {
			out.add(m.group());
		}
		return out;
	}
}
