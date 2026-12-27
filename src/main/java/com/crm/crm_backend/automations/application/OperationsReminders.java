package com.crm.crm_backend.automations.application;

import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.crm.crm_backend.automations.application.AutomationStore.Person;
import com.crm.crm_backend.automations.application.AutomationStore.Practice;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;
import com.crm.crm_backend.operations.api.dto.OpsDtos.ComplianceItem;
import com.crm.crm_backend.operations.application.ComplianceService;
import com.crm.crm_backend.operations.application.ComplianceService.PayerIssue;
import com.crm.crm_backend.operations.application.ComplianceService.PayerProblem;
import com.crm.crm_backend.operations.application.OfficialChecks;
import com.crm.crm_backend.operations.application.OpsSupport;
import com.crm.crm_backend.operations.domain.EmploymentStatus;
import com.crm.crm_backend.operations.domain.InventoryItem;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.domain.Vendor;
import com.crm.crm_backend.operations.domain.VendorBaaStatus;
import com.crm.crm_backend.operations.infrastructure.InventoryItemRepository;
import com.crm.crm_backend.operations.infrastructure.InventoryRequestRepository;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.operations.infrastructure.VendorRepository;

/** Morning reminders of the Operations module: credentials, vendors and supplies. */
@Component
public class OperationsReminders {

	private static final int[] CREDENTIAL_DAYS = { 1, 7, 14, 30, 60, 90 };
	private static final int[] CONTRACT_DAYS = { 7, 30, 60 };
	private static final int EXPIRING_SUPPLY_DAYS = 30;
	static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US);
	/** Work of the managers, not of the provider. */
	private static final Set<String> MANAGER_KINDS = Set.of("Payer", "Privileges");
	private static final Set<String> OPEN_REQUESTS = Set.of("Requested", "Approved", "Ordered");
	static final String SIGNATURE = "\n\n— Utessa";

	private final AutomationStore store;
	private final AutomationMessages messages;
	private final ComplianceService compliance;
	private final VendorRepository vendors;
	private final InventoryItemRepository supplies;
	private final InventoryRequestRepository requests;
	private final OfficialChecks checks;
	private final StaffMemberRepository staff;

	public OperationsReminders(AutomationStore store, AutomationMessages messages, ComplianceService compliance, VendorRepository vendors,
			InventoryItemRepository supplies, InventoryRequestRepository requests, OfficialChecks checks, StaffMemberRepository staff) {
		this.store = store;
		this.messages = messages;
		this.compliance = compliance;
		this.vendors = vendors;
		this.supplies = supplies;
		this.requests = requests;
		this.checks = checks;
		this.staff = staff;
	}

	/* ── Licenses and credentials ───────────────────────────────────── */

	@ScheduledJob(key = "credentials", name = "Licenses and credentials expiring", group = "Operations", every = "600000",
			about = "At 7:00 in each practice's time: warns providers and managers before a credential expires.")
	public void credentials() {
		credentials(Instant.now());
	}

	void credentials(Instant now) {
		store.daily(Automation.CREDENTIALS, 7, false, now, this::credentials);
	}

	private void credentials(Practice practice, LocalDate today) {
		UUID org = practice.id();
		List<String> expired = new ArrayList<>();
		List<String> soon = new ArrayList<>();
		List<String> noDate = new ArrayList<>();
		for (ComplianceService.Checked c : compliance.check(org, today)) {
			StaffMember provider = c.provider();
			String name = OpsSupport.displayName(provider);
			// Someone who left the practice has no login here any more, and gets nothing.
			Person login = provider.getUserId() == null ? null : store.member(org, provider.getUserId());
			for (ComplianceItem item : c.result().openItems()) {
				if ("MISSING".equals(item.state()) && item.label().endsWith("date not set")) {
					noDate.add("• " + name + ": " + item.label());
				}
				if (item.dueOn() == null || !("EXPIRED".equals(item.state()) || "DUE".equals(item.state()))) {
					continue;
				}
				String mark = "cred:" + provider.getId() + ":" + key(item) + ":" + item.dueOn() + ":" + step(item.days(), CREDENTIAL_DAYS);
				if (!store.first(org, mark)) {
					continue;
				}
				boolean past = item.days() < 0;
				(past ? expired : soon).add("• " + name + ": " + item.label() + ", "
						+ (past ? "expired " + DATE.format(item.dueOn()) : DATE.format(item.dueOn()) + " (" + left(item.days()) + ")"));
				if (login != null && !MANAGER_KINDS.contains(item.kind())) {
					tellProvider(org, login, item, past);
				}
			}
		}
		boolean monday = today.getDayOfWeek() == DayOfWeek.MONDAY;
		if (!monday) {
			noDate.clear();
		}
		int count = expired.size() + soon.size() + noDate.size();
		if (count == 0) {
			return;
		}
		String subject = count == 1 ? "1 credential needs attention at " + practice.name() : count + " credentials need attention at " + practice.name();
		String body = section("Expired", expired) + section("Expiring soon", soon) + section("Date missing", noDate)
				+ "Update the date in Utessa after each renewal.";
		tell(org, Automation.CREDENTIALS, subject, body, "Open compliance", "/app/providers/compliance");
	}

	private void tellProvider(UUID org, Person to, ComplianceItem item, boolean past) {
		String what = inSentence(item.label());
		String date = DATE.format(item.dueOn());
		String title = "Your " + what + (past ? " has expired" : item.days() == 0 ? " expires today" : " expires in " + left(item.days()));
		String text = past
				? "Your " + what + " expired on " + date + ". Please talk to your manager today, and upload the new one in Utessa once it is renewed."
				: "Your " + what + " expires on " + date + ". Please renew it and upload the new one in Utessa."
						+ "\n\nIf you already renewed it, ask your manager to update the date and these reminders will stop.";
		if (ComplianceService.CAQH_ATTESTATION.equals(item.label())) {
			text = "Your CAQH attestation " + (past ? "was due on " : "is due on ") + date
					+ ". Please sign in to CAQH, check your details and attest. Then add the date in My profile, under Licenses and credentials, and these reminders will stop.";
			title = past ? "Your CAQH attestation is late" : item.days() == 0 ? "Your CAQH attestation is due today" : "Your CAQH attestation is due in " + left(item.days());
		}
		messages.alert(org, Automation.CREDENTIALS, to.userId(), title, text, "/app/profile", past || item.days() <= 7, false);
		messages.email(org, Automation.CREDENTIALS, to, title, "Hi " + to.firstName() + ",\n\n" + text + SIGNATURE, "Open my profile", "/app/profile");
		JobRun.ok(1);
	}

	/* ── Payer applications ─────────────────────────────────────────── */

	@ScheduledJob(key = "payer-follow-ups", name = "Payer applications that need action", group = "Operations", every = "600000",
			about = "At 7:00 in each practice's time: denied, information requested, late follow-ups and slow applications.")
	public void payers() {
		payers(Instant.now());
	}

	void payers(Instant now) {
		store.daily(Automation.PAYER_FOLLOW_UPS, 7, false, now, this::payers);
	}

	private void payers(Practice practice, LocalDate today) {
		UUID org = practice.id();
		Map<UUID, Person> canOpen = store.people(org, Automation.PAYER_FOLLOW_UPS).stream().collect(Collectors.toMap(Person::userId, p -> p));
		// Null: nobody is assigned, or that person left or can no longer open the page
		Map<UUID, Map<PayerProblem, List<String>>> byPerson = new HashMap<>();
		Set<String> stillTrue = new HashSet<>();
		for (PayerIssue i : compliance.payerIssues(org, today)) {
			UUID owner = canOpen.containsKey(i.ownerUserId()) ? i.ownerUserId() : null;
			String mark = "payer:" + i.enrollmentId() + ":" + i.problem() + ":" + i.since() + ":" + owner;
			stillTrue.add(mark);
			if (store.firstIn(org, mark, 7)) {
				byPerson.computeIfAbsent(owner, k -> new EnumMap<>(PayerProblem.class)).computeIfAbsent(i.problem(), k -> new ArrayList<>()).add(line(i, today));
			}
		}
		store.forget(org, "payer:", stillTrue);
		Map<Person, Map<PayerProblem, List<String>>> emails = new LinkedHashMap<>();
		byPerson.forEach((owner, problems) -> {
			for (Person to : owner == null ? store.recipients(org, Automation.PAYER_FOLLOW_UPS) : List.of(canOpen.get(owner))) {
				Map<PayerProblem, List<String>> all = emails.computeIfAbsent(to, k -> new EnumMap<>(PayerProblem.class));
				problems.forEach((problem, lines) -> all.computeIfAbsent(problem, k -> new ArrayList<>()).addAll(lines));
			}
		});
		emails.forEach((to, problems) -> {
			int count = problems.values().stream().mapToInt(List::size).sum();
			String subject = count == 1 ? "1 payer application needs action at " + practice.name() : count + " payer applications need action at " + practice.name();
			String body = section("Denied", problems.getOrDefault(PayerProblem.DENIED, List.of()))
					+ section("Payer asked for information", problems.getOrDefault(PayerProblem.INFO_REQUESTED, List.of()))
					+ section("Follow-up is late", problems.getOrDefault(PayerProblem.FOLLOW_UP_LATE, List.of()))
					+ section("Waiting longer than usual", problems.getOrDefault(PayerProblem.SLOW, List.of()))
					+ "Update the status or the next follow-up day in Utessa. You hear again in a week if nothing changes.";
			messages.email(org, Automation.PAYER_FOLLOW_UPS, to, subject, "Hi " + to.firstName() + ",\n\n" + body + SIGNATURE, "Open credentialing", "/app/providers/payers");
			JobRun.ok(1);
		});
	}

	private static String line(PayerIssue i, LocalDate today) {
		String start = "• " + OpsSupport.displayName(i.provider()) + ", " + i.payer();
		return switch (i.problem()) {
			case DENIED -> start;
			case INFO_REQUESTED -> start + (i.since() == null ? "" : ", follow-up day " + DATE.format(i.since()));
			case FOLLOW_UP_LATE -> start + ", was due " + DATE.format(i.since());
			case SLOW -> start + ", sent " + DATE.format(i.since()) + " (" + left(ChronoUnit.DAYS.between(i.since(), today)) + ", usually " + left(i.usualDays()) + ")";
		};
	}

	/* ── Exclusion and NPI checks ───────────────────────────────────── */

	@ScheduledJob(key = "official-check-alerts", name = "Exclusion and NPI checks to review", group = "Operations", every = "600000",
			about = "At 7:00 in each practice's time: lists possible exclusion matches and NPI problems that nobody reviewed.")
	public void officialChecks() {
		officialChecks(Instant.now());
	}

	void officialChecks(Instant now) {
		store.daily(Automation.OFFICIAL_CHECKS, 7, false, now, this::officialChecks);
	}

	private void officialChecks(Practice practice, LocalDate today) {
		UUID org = practice.id();
		Map<UUID, List<OfficialChecks.Finding>> all = checks.problems(org);
		Set<String> stillTrue = new HashSet<>();
		List<String> providers = new ArrayList<>();
		List<String> others = new ArrayList<>();
		for (StaffMember m : staff.findByOrganizationIdOrderByLastNameAscFirstNameAsc(org)) {
			if (m.getStatus() == EmploymentStatus.INACTIVE) {
				continue;
			}
			for (OfficialChecks.Finding f : all.getOrDefault(m.getId(), List.of())) {
				if (!"OPEN".equals(f.status())) {
					continue;
				}
				String mark = "check:" + f.id();
				stillTrue.add(mark);
				if (store.firstIn(org, mark, 7)) {
					(m.isProvider() ? providers : others).add("• " + OpsSupport.displayName(m) + ": " + f.title());
				}
			}
		}
		store.forget(org, "check:", stillTrue);
		for (Person to : store.recipients(org, Automation.OFFICIAL_CHECKS)) {
			List<String> lines = new ArrayList<>(providers);
			// Staff records are private: only people who may open them hear about them
			if (store.permissions(org, to.userId()).contains(OpsSupport.STAFF)) {
				lines.addAll(others);
			}
			if (lines.isEmpty()) {
				continue;
			}
			String subject = lines.size() == 1 ? "1 check to review at " + practice.name() : lines.size() + " checks to review at " + practice.name();
			messages.email(org, Automation.OFFICIAL_CHECKS, to, subject, "Hi " + to.firstName() + ",\n\n" + String.join("\n", lines)
					+ "\n\nA possible match can be someone else with the same name. Please open it, compare the details and record your answer. You hear again in a week if nobody does."
					+ SIGNATURE, "Open official checks", "/app/providers/checks");
			JobRun.ok(1);
		}
	}

	/* ── Vendors ────────────────────────────────────────────────────── */

	@ScheduledJob(key = "vendors", name = "Vendor contracts and unsigned BAAs", group = "Operations", every = "600000",
			about = "At 7:00 in each practice's time: warns before a contract ends and lists unsigned BAAs once a week.")
	public void vendors() {
		vendors(Instant.now());
	}

	void vendors(Instant now) {
		store.daily(Automation.VENDORS, 7, false, now, this::vendors);
	}

	private void vendors(Practice practice, LocalDate today) {
		UUID org = practice.id();
		List<String> unsigned = new ArrayList<>();
		for (Vendor v : vendors.findByOrganizationIdOrderByNameAsc(org)) {
			if (!v.isActive()) {
				continue;
			}
			if (v.getBaaStatus() == VendorBaaStatus.PENDING || v.getBaaStatus() == VendorBaaStatus.MISSING) {
				unsigned.add("• " + v.getName());
			}
			if (v.getContractEnd() == null) {
				continue;
			}
			long days = ChronoUnit.DAYS.between(today, v.getContractEnd());
			if (days < 0 || days > CONTRACT_DAYS[CONTRACT_DAYS.length - 1]
					|| !store.first(org, "contract:" + v.getId() + ":" + v.getContractEnd() + ":" + (days == 0 ? "7" : step(days, CONTRACT_DAYS)))) {
				continue;
			}
			tell(org, Automation.VENDORS, "Contract with " + v.getName() + (days == 0 ? " ends today" : " ends in " + left(days)),
					"The contract with " + v.getName() + " ends on " + DATE.format(v.getContractEnd())
							+ ". Decide if you want to renew, change or end it, then update the date in Utessa.",
					"Open vendor", "/app/vendors/" + v.getId());
		}
		if (!unsigned.isEmpty() && store.firstIn(org, "baa", 7)) {
			tell(org, Automation.VENDORS, "BAA not signed: " + unsigned.size() + (unsigned.size() == 1 ? " vendor" : " vendors"),
					(unsigned.size() == 1 ? "This vendor is" : "These vendors are") + " still marked as waiting for a signed BAA:\n" + String.join("\n", unsigned)
							+ "\n\nIf a vendor handles patient information, get the BAA signed before sharing any.",
					"Open vendors", "/app/vendors");
		}
	}

	/* ── Supplies ───────────────────────────────────────────────────── */

	@ScheduledJob(key = "supplies", name = "Low stock and expiring supplies", group = "Operations", every = "600000",
			about = "At 7:00 in each practice's time: lists supplies that are low, expiring or expired.")
	public void supplies() {
		supplies(Instant.now());
	}

	void supplies(Instant now) {
		store.daily(Automation.SUPPLIES, 7, false, now, this::supplies);
	}

	private void supplies(Practice practice, LocalDate today) {
		UUID org = practice.id();
		Set<UUID> requested = requests.findByOrganizationIdOrderByCreatedAtDesc(org).stream()
				.filter(r -> r.getItemId() != null && OPEN_REQUESTS.contains(r.getStatus())).map(r -> r.getItemId()).collect(Collectors.toSet());
		List<String> low = new ArrayList<>();
		List<String> soon = new ArrayList<>();
		List<String> expired = new ArrayList<>();
		Set<String> stillTrue = new HashSet<>();
		for (InventoryItem i : supplies.findByOrganizationIdOrderByNameAsc(org)) {
			if (i.getReorderLevel() != null && i.getQty() <= i.getReorderLevel()) {
				String mark = "supply:low:" + i.getId();
				stillTrue.add(mark);
				if (store.firstIn(org, mark, 7)) {
					low.add("• " + i.getName() + ": " + i.getQty() + " left, reorder at " + i.getReorderLevel() + (requested.contains(i.getId()) ? " (already requested)" : ""));
				}
			}
			if (i.getExpiresOn() != null && i.getQty() > 0 && !i.getExpiresOn().isAfter(today.plusDays(EXPIRING_SUPPLY_DAYS))) {
				boolean past = i.getExpiresOn().isBefore(today);
				String mark = "supply:" + (past ? "expired:" : "expiring:") + i.getId() + ":" + i.getExpiresOn();
				stillTrue.add(mark);
				if (store.firstIn(org, mark, 7)) {
					(past ? expired : soon).add("• " + i.getName() + ": " + DATE.format(i.getExpiresOn()));
				}
			}
		}
		// Restocked: the next time it runs low is news again.
		store.forget(org, "supply:", stillTrue);
		int count = low.size() + soon.size() + expired.size();
		if (count == 0) {
			return;
		}
		tell(org, Automation.SUPPLIES, count == 1 ? "1 supply needs attention" : count + " supplies need attention",
				(section("Expired: do not use", expired) + section("Running low", low) + section("Expiring soon", soon)).trim(), "Open inventory", "/app/inventory");
	}

	/* ── Shared ─────────────────────────────────────────────────────── */

	private void tell(UUID org, Automation a, String subject, String body, String button, String path) {
		for (Person to : store.recipients(org, a)) {
			messages.email(org, a, to, subject, "Hi " + to.firstName() + ",\n\n" + body + SIGNATURE, button, path);
			JobRun.ok(1);
		}
	}

	/** The reminder this day belongs to, so a missed day is caught up once. After the date: one step for each week. */
	static String step(long days, int[] steps) {
		if (days <= 0) {
			return "past" + (-days / 7);
		}
		for (int s : steps) {
			if (days <= s) {
				return String.valueOf(s);
			}
		}
		throw new IllegalArgumentException("Too early: " + days);
	}

	private static String key(ComplianceItem item) {
		return UUID.nameUUIDFromBytes((item.kind() + "|" + item.label() + "|" + item.detail()).getBytes(StandardCharsets.UTF_8)).toString();
	}

	private static String left(long days) {
		return days == 0 ? "today" : days == 1 ? "1 day" : days + " days";
	}

	private static String section(String title, List<String> lines) {
		return lines.isEmpty() ? "" : title + ":\n" + String.join("\n", lines) + "\n\n";
	}

	private static String inSentence(String label) {
		return "State license".equals(label) || "Board certification".equals(label) ? label.substring(0, 1).toLowerCase(Locale.ROOT) + label.substring(1) : label;
	}
}
