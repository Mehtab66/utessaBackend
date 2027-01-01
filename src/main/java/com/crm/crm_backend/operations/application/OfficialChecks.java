package com.crm.crm_backend.operations.application;

import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.automations.application.Automation;
import com.crm.crm_backend.automations.application.AutomationStore;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;
import com.crm.crm_backend.marketing.api.dto.MktDtos.NpiResult;
import com.crm.crm_backend.marketing.application.NpiRegistryClient;
import com.crm.crm_backend.operations.application.ExclusionLists.Entry;
import com.crm.crm_backend.operations.application.ExclusionLists.ListStatus;
import com.crm.crm_backend.operations.domain.EmploymentStatus;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.shared.tenant.TenantContext;

/**
 * Checks everyone who works here against the NPI registry and the federal exclusion lists, and keeps the proof. A
 * check only finds what could be a problem: a person always decides.
 */
@Service
public class OfficialChecks {

	public static final String NPI = "NPI";
	public static final String CAQH = "CAQH";
	/** Checks people do themselves on another website, and record here. */
	private static final Map<String, String> BY_HAND = Map.of("STATE_BOARD", "State board", "NPDB", "NPDB");
	private static final int NPI_EVERY_DAYS = 30;
	private static final int NPI_PER_RUN = 200;
	private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US);

	/** {@code firstCheckedAt} is earlier than {@code checkedAt} when the same answer came again in that month. */
	public record Check(UUID id, UUID staffId, String source, String result, String note, LocalDate listDate, Instant firstCheckedAt, Instant checkedAt, String checkedBy) {
	}

	public record Finding(UUID id, UUID staffId, String source, String title, String details, String status, String reason, String reviewedBy, Instant reviewedAt,
			Instant firstSeenAt) {
	}

	public record PersonChecks(UUID staffId, String name, boolean provider, String jobTitle, String department, String npi, List<Check> latest, List<Finding> findings) {
	}

	public record Overview(List<ListStatus> lists, List<PersonChecks> people) {
	}

	public record CaqhDates(String caqhId, LocalDate attestedOn, LocalDate dueOn, int cycleDays) {
	}

	public record PersonDetail(List<ListStatus> lists, List<Check> checks, List<Finding> findings, CaqhDates caqh, boolean dateOfBirthMissing) {
	}

	public record ReviewRequest(String status, String reason) {
	}

	public record RecordRequest(String source, LocalDate checkedOn, String result, String note) {
	}

	public record CaqhRequest(LocalDate attestedOn, boolean illinois) {
	}

	private record Found(String key, String title, String details, String status) {
	}

	private final OpsSupport ops;
	private final StaffMemberRepository staff;
	private final ExclusionLists lists;
	private final NpiRegistryClient registry;
	private final AutomationStore automations;
	private final JdbcTemplate jdbc;
	private final TransactionTemplate tx;

	public OfficialChecks(OpsSupport ops, StaffMemberRepository staff, ExclusionLists lists, NpiRegistryClient registry, AutomationStore automations,
			JdbcTemplate jdbc, PlatformTransactionManager tm) {
		this.ops = ops;
		this.staff = staff;
		this.lists = lists;
		this.registry = registry;
		this.automations = automations;
		this.jdbc = jdbc;
		this.tx = new TransactionTemplate(tm);
	}

	/* ── Job ────────────────────────────────────────────────────────── */

	@ScheduledJob(key = "official-checks", name = "Exclusion and NPI checks", group = "Operations", every = "3600000",
			about = "Every hour: checks new and changed people, everyone when a new exclusion list came, and each NPI once a month.")
	public void run() {
		int npiLeft = NPI_PER_RUN;
		for (UUID org : jdbc.queryForList("SELECT DISTINCT organization_id FROM organization_services WHERE service = 'ops'", UUID.class)) {
			TenantContext.set(org, null, null);
			try {
				if (automations.moduleOn(org, Automation.OFFICIAL_CHECKS)) {
					npiLeft = checkPractice(org, npiLeft);
				}
			} catch (RuntimeException ex) {
				JobRun.problem(org, ex);
			} finally {
				TenantContext.clear();
			}
		}
	}

	/** Checks what is due, and returns how many more NPIs may be looked up in this run. */
	int checkPractice(UUID org, int npiLeft) {
		Map<UUID, Map<String, Check>> last = latest(org);
		Map<UUID, Map<String, String>> keys = personKeys(org);
		List<ListStatus> loaded = lists.status().stream().filter(l -> l.listDate() != null).toList();
		for (StaffMember m : working(org)) {
			try {
				Map<String, Check> mine = last.getOrDefault(m.getId(), Map.of());
				Map<String, String> seen = keys.getOrDefault(m.getId(), Map.of());
				for (ListStatus list : loaded) {
					Check c = mine.get(list.source());
					if (c == null || !list.listDate().equals(c.listDate()) || !exclusionKey(m).equals(seen.get(list.source()))) {
						checkList(m, list, null);
						JobRun.ok(1);
					}
				}
				Check npi = mine.get(NPI);
				boolean due = npi == null || !npiKey(m).equals(seen.get(NPI)) || npi.checkedAt().isBefore(Instant.now().minusSeconds(NPI_EVERY_DAYS * 86_400L));
				if (due && npiLeft > 0 && (m.getNpi() != null || npi != null && !"NONE".equals(npi.result()))) {
					npiLeft--;
					checkNpi(m, null);
					JobRun.ok(1);
				}
			} catch (RuntimeException ex) {
				JobRun.problem(org, ex);
				if (ex instanceof ApiException) {
					// The registry does not answer: no use asking for the others now
					npiLeft = 0;
				}
			}
		}
		return npiLeft;
	}

	private List<StaffMember> working(UUID org) {
		return staff.findByOrganizationIdOrderByLastNameAscFirstNameAsc(org).stream().filter(m -> m.getStatus() != EmploymentStatus.INACTIVE).toList();
	}

	/* ── Exclusion lists ────────────────────────────────────────────── */

	private void checkList(StaffMember m, ListStatus list, String by) {
		List<Entry> hits = matches(m, list.source());
		String name = ExclusionLists.OIG.equals(list.source()) ? "the OIG exclusion list" : "the SAM.gov exclusion list";
		List<Found> found = hits.stream().map(e -> new Found(e.key(), "Possible match on " + name, describe(e, m), "OPEN")).toList();
		tx.executeWithoutResult(s -> {
			sync(m, list.source(), found);
			save(m, list.source(), hits.isEmpty() ? "CLEAR" : "FOUND", null, list.listDate(), exclusionKey(m), by);
		});
	}

	private List<Entry> matches(StaffMember m, String source) {
		List<Entry> hits = lists.candidates(source, m.getNpi(), m.getLastName()).stream().filter(e -> couldBe(m, e)).toList();
		if (hits.isEmpty() || !ExclusionLists.SAM.equals(source) || m.getDateOfBirth() == null) {
			return hits;
		}
		// SAM.gov has no birth dates, but its HHS entries come from OIG, which has them. When OIG lists this name only with
		// other birth dates, the HHS entry is someone else too.
		List<Entry> same = lists.candidates(ExclusionLists.OIG, m.getNpi(), m.getLastName()).stream()
				.filter(e -> e.last().equals(ExclusionLists.lastKey(m.getLastName())) && e.first().equals(ExclusionLists.letters(m.getFirstName()))).toList();
		boolean someoneElse = !same.isEmpty() && same.stream().allMatch(e -> e.bornOn() != null && !e.bornOn().equals(m.getDateOfBirth()));
		return hits.stream().filter(e -> !(someoneElse && "HHS".equalsIgnoreCase(e.agency()) && (e.npi() == null || !e.npi().equals(m.getNpi())))).toList();
	}

	/** The same NPI, or the same birth date and a similar name, or the same name when a birth date is missing. */
	static boolean couldBe(StaffMember m, Entry e) {
		if (e.npi() != null && e.npi().equals(m.getNpi())) {
			return true;
		}
		String first = ExclusionLists.letters(m.getFirstName());
		if (first.isEmpty() || e.first().isEmpty()) {
			return false;
		}
		if (m.getDateOfBirth() != null && e.bornOn() != null) {
			return m.getDateOfBirth().equals(e.bornOn()) && first.charAt(0) == e.first().charAt(0);
		}
		if (e.npi() != null && m.getNpi() != null) {
			return false;
		}
		String middle = ExclusionLists.letters(m.getMiddleName());
		return e.last().equals(ExclusionLists.lastKey(m.getLastName())) && e.first().equals(first)
				&& (middle.isEmpty() || e.middle().isEmpty() || middle.charAt(0) == e.middle().charAt(0));
	}

	private static String describe(Entry e, StaffMember m) {
		String born = e.bornOn() == null ? "The list has no birth date, so compare the other details"
				: m.getDateOfBirth() == null ? "Born " + DATE.format(e.bornOn()) + ", but this profile has no birth date to compare" : "Born " + DATE.format(e.bornOn());
		return Stream.of(e.name(), e.npi() == null ? null : "NPI " + e.npi(), born,
				Stream.of(e.city(), e.state()).filter(Objects::nonNull).collect(Collectors.joining(", ")),
				e.excludedOn() == null ? null : "excluded since " + DATE.format(e.excludedOn()), e.agency() == null ? null : "by " + e.agency(),
				e.reason() == null ? null : "reason: " + e.reason()).filter(v -> v != null && !v.isBlank()).collect(Collectors.joining(" · "));
	}

	/* ── NPI ────────────────────────────────────────────────────────── */

	/** What the registry says about a number, or null when it is unknown or switched off. */
	public NpiResult lookUp(UserPrincipal principal, String npi) {
		ops.requireAny(principal, OpsSupport.CREDS, OpsSupport.STAFF);
		return find(npi);
	}

	private NpiResult find(String npi) {
		String number = npi == null ? "" : npi.trim();
		if (!number.matches("\\d{10}")) {
			throw ApiException.badRequest("An NPI has 10 digits.");
		}
		return registry.search(new NpiRegistryClient.Query(null, null, null, null, null, null, null, number)).stream()
				.filter(r -> number.equals(r.npi())).findFirst().orElse(null);
	}

	/** Asks the registry first and saves after, so no database transaction waits for the internet. */
	private void checkNpi(StaffMember m, String by) {
		String number = m.getNpi();
		String title = null;
		String details = null;
		if (number != null) {
			NpiResult r = number.matches("\\d{10}") ? find(number) : null;
			if (r == null) {
				title = "NPI not found in the registry";
				details = number + " is wrong, or it was deactivated.";
			} else if (!"Active".equals(r.status())) {
				title = "NPI is not active";
				details = number + " belongs to " + r.name() + ".";
			} else if (!"Individual".equals(r.type())) {
				title = "NPI belongs to an organization";
				details = number + " belongs to " + r.name() + ".";
			} else if (!sameName(m, r)) {
				title = "NPI registry shows another name";
				details = number + " belongs to " + r.name() + ".";
			}
		}
		List<Found> found = title == null ? List.of() : List.of(new Found(uuid(number + "|" + title + "|" + details + "|" + OpsSupport.displayName(m)), title, details, "OPEN"));
		tx.executeWithoutResult(s -> {
			sync(m, NPI, found);
			save(m, NPI, number == null ? "NONE" : found.isEmpty() ? "CLEAR" : "FOUND", null, null, npiKey(m), by);
		});
	}

	static boolean sameName(StaffMember m, NpiResult r) {
		Set<String> firsts = Stream.of(m.getFirstName(), m.getPreferredName(), m.getMiddleName()).map(ExclusionLists::letters).filter(f -> f.length() > 1).collect(Collectors.toSet());
		return Stream.concat(Stream.of(r.name()), r.otherNames() == null ? Stream.empty() : r.otherNames().stream()).filter(Objects::nonNull).anyMatch(name -> {
			String[] words = name.trim().split("\\s+", 2);
			String first = ExclusionLists.letters(words[0]);
			Set<String> last = words.length < 2 ? Set.of() : new HashSet<>(ExclusionLists.lastParts(words[1]));
			last.retainAll(ExclusionLists.lastParts(m.getLastName()));
			// "Chris" and "Christopher"
			return !last.isEmpty() && firsts.stream().anyMatch(f -> f.startsWith(first) || first.startsWith(f));
		});
	}

	/* ── Saving ─────────────────────────────────────────────────────── */

	private void sync(StaffMember m, String source, List<Found> found) {
		for (Found f : found) {
			jdbc.update("""
					INSERT INTO ops_check_findings (id, organization_id, staff_id, source, finding_key, title, details, status) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
					ON CONFLICT (staff_id, source, finding_key) DO UPDATE SET last_seen_at = NOW(), title = EXCLUDED.title, details = EXCLUDED.details,
					  status = CASE WHEN ops_check_findings.status = 'GONE' THEN EXCLUDED.status ELSE ops_check_findings.status END
					""", UUID.randomUUID(), m.getOrganizationId(), m.getId(), source, f.key(), f.title(), f.details(), f.status());
		}
		Set<String> still = found.stream().map(Found::key).collect(Collectors.toSet());
		for (String key : jdbc.queryForList("SELECT finding_key FROM ops_check_findings WHERE staff_id = ? AND source = ? AND status IN ('OPEN', 'CONFIRMED')", String.class, m.getId(), source)) {
			if (!still.contains(key)) {
				jdbc.update("UPDATE ops_check_findings SET status = 'GONE' WHERE staff_id = ? AND source = ? AND finding_key = ?", m.getId(), source, key);
			}
		}
	}

	private void save(StaffMember m, String source, String result, String note, LocalDate listDate, String personKey, String by) {
		int same = by != null ? 0 : jdbc.update("""
				UPDATE ops_checks SET checked_at = NOW(), list_date = ? WHERE id = (SELECT id FROM ops_checks WHERE staff_id = ? AND source = ? ORDER BY checked_at DESC LIMIT 1)
				AND result = ? AND person_key = ? AND checked_by IS NULL AND date_trunc('month', first_checked_at) = date_trunc('month', NOW())
				""", listDate == null ? null : Date.valueOf(listDate), m.getId(), source, result, personKey);
		if (same == 0) {
			insert(m, source, result, note, listDate, personKey, by, Instant.now());
		}
	}

	private void insert(StaffMember m, String source, String result, String note, LocalDate listDate, String personKey, String by, Instant at) {
		jdbc.update("""
				INSERT INTO ops_checks (id, organization_id, staff_id, source, result, note, list_date, person_key, first_checked_at, checked_at, checked_by)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
				""", UUID.randomUUID(), m.getOrganizationId(), m.getId(), source, result, note, listDate == null ? null : Date.valueOf(listDate), personKey,
				Timestamp.from(at), Timestamp.from(at), by);
	}

	/** Changes when something changes that a check compares, so the person is checked again. */
	private static String exclusionKey(StaffMember m) {
		return uuid(String.join("|", m.getFirstName(), String.valueOf(m.getMiddleName()), m.getLastName(), String.valueOf(m.getDateOfBirth()), String.valueOf(m.getNpi())));
	}

	private static String npiKey(StaffMember m) {
		return uuid(String.join("|", m.getFirstName(), String.valueOf(m.getMiddleName()), String.valueOf(m.getPreferredName()), m.getLastName(), String.valueOf(m.getNpi())));
	}

	private static String uuid(String v) {
		return UUID.nameUUIDFromBytes(v.getBytes(StandardCharsets.UTF_8)).toString();
	}

	/* ── Reading ────────────────────────────────────────────────────── */

	private static final String LATEST = "SELECT DISTINCT ON (staff_id, source) * FROM ops_checks WHERE organization_id = ? ORDER BY staff_id, source, checked_at DESC";

	private static Check check(java.sql.ResultSet rs) throws java.sql.SQLException {
		return new Check(rs.getObject("id", UUID.class), rs.getObject("staff_id", UUID.class), rs.getString("source"), rs.getString("result"), rs.getString("note"),
				rs.getObject("list_date", LocalDate.class), rs.getTimestamp("first_checked_at").toInstant(), rs.getTimestamp("checked_at").toInstant(), rs.getString("checked_by"));
	}

	private Map<UUID, Map<String, Check>> latest(UUID org) {
		Map<UUID, Map<String, Check>> out = new HashMap<>();
		jdbc.query(LATEST, (rs, i) -> check(rs), org).forEach(c -> out.computeIfAbsent(c.staffId(), k -> new HashMap<>()).put(c.source(), c));
		return out;
	}

	private Map<UUID, Map<String, String>> personKeys(UUID org) {
		Map<UUID, Map<String, String>> out = new HashMap<>();
		jdbc.query(LATEST, rs -> {
			out.computeIfAbsent(rs.getObject("staff_id", UUID.class), k -> new HashMap<>()).put(rs.getString("source"), rs.getString("person_key"));
		}, org);
		return out;
	}

	private static Finding finding(java.sql.ResultSet rs) throws java.sql.SQLException {
		Timestamp reviewed = rs.getTimestamp("reviewed_at");
		return new Finding(rs.getObject("id", UUID.class), rs.getObject("staff_id", UUID.class), rs.getString("source"), rs.getString("title"), rs.getString("details"),
				rs.getString("status"), rs.getString("reason"), rs.getString("reviewed_by"), reviewed == null ? null : reviewed.toInstant(), rs.getTimestamp("first_seen_at").toInstant());
	}

	/** What still needs a person, or was confirmed, for everyone in the practice. */
	public Map<UUID, List<Finding>> problems(UUID org) {
		return jdbc.query("SELECT * FROM ops_check_findings WHERE organization_id = ? AND status IN ('OPEN', 'CONFIRMED') ORDER BY first_seen_at, id", (rs, i) -> finding(rs), org)
				.stream().collect(Collectors.groupingBy(Finding::staffId));
	}

	private static String permission(StaffMember m) {
		return m.isProvider() ? OpsSupport.CREDS : OpsSupport.STAFF;
	}

	private StaffMember person(UserPrincipal principal, UUID staffId) {
		ops.requireAny(principal, OpsSupport.CREDS, OpsSupport.STAFF);
		StaffMember m = ops.staff(staffId);
		ops.require(principal, permission(m));
		return m;
	}

	/** Everyone who works here and whom this user may see. */
	@Transactional(readOnly = true)
	public Overview overview(UserPrincipal principal) {
		ops.requireAny(principal, OpsSupport.CREDS, OpsSupport.STAFF);
		UUID org = ops.orgId();
		Map<UUID, Map<String, Check>> last = latest(org);
		Map<UUID, List<Finding>> open = problems(org);
		return new Overview(lists.status(), working(org).stream().filter(m -> ops.has(principal, permission(m)))
				.map(m -> new PersonChecks(m.getId(), OpsSupport.displayName(m), m.isProvider(), m.getJobTitle(), m.getDepartment(), m.getNpi(),
						List.copyOf(last.getOrDefault(m.getId(), Map.of()).values()), open.getOrDefault(m.getId(), List.of()))).toList());
	}

	@Transactional(readOnly = true)
	public PersonDetail detail(UserPrincipal principal, UUID staffId) {
		return detail(person(principal, staffId));
	}

	private PersonDetail detail(StaffMember m) {
		return new PersonDetail(lists.status(),
				jdbc.query("SELECT * FROM ops_checks WHERE organization_id = ? AND staff_id = ? AND result <> 'NONE' ORDER BY checked_at DESC, id", (rs, i) -> check(rs), m.getOrganizationId(), m.getId()),
				jdbc.query("SELECT * FROM ops_check_findings WHERE organization_id = ? AND staff_id = ? ORDER BY (status = 'OPEN') DESC, first_seen_at DESC, id", (rs, i) -> finding(rs),
						m.getOrganizationId(), m.getId()),
				caqh(m), m.getDateOfBirth() == null);
	}

	/* ── What people do ─────────────────────────────────────────────── */

	/** Checks one person now. */
	public PersonDetail runNow(UserPrincipal principal, UUID staffId) {
		StaffMember m = person(principal, staffId);
		String by = ops.actorName(principal);
		lists.status().stream().filter(l -> l.listDate() != null).forEach(l -> checkList(m, l, by));
		if (m.getNpi() != null) {
			checkNpi(m, by);
		}
		return detail(m);
	}

	/** A person decides about a finding. "Not a problem" needs a reason, because an auditor will ask for it. */
	@Transactional
	public PersonDetail review(UserPrincipal principal, UUID findingId, ReviewRequest r) {
		ops.requireAny(principal, OpsSupport.CREDS, OpsSupport.STAFF);
		Finding f = jdbc.query("SELECT * FROM ops_check_findings WHERE id = ? AND organization_id = ?", (rs, i) -> finding(rs), findingId, ops.orgId()).stream().findFirst()
				.orElseThrow(() -> ApiException.notFound("This finding was not found."));
		StaffMember m = person(principal, f.staffId());
		if (r == null || r.status() == null || !Set.of("CLEARED", "CONFIRMED").contains(r.status())) {
			throw ApiException.badRequest("Choose an answer.");
		}
		if (NPI.equals(f.source()) && "CONFIRMED".equals(r.status())) {
			throw ApiException.badRequest("Correct the NPI or the name on the profile instead.");
		}
		String reason = OpsSupport.clean(r.reason());
		if (reason == null || reason.length() > 1000) {
			throw ApiException.badRequest("Write how you checked it, in up to 1,000 characters.");
		}
		jdbc.update("UPDATE ops_check_findings SET status = ?, reason = ?, reviewed_by = ?, reviewed_at = NOW() WHERE id = ?", r.status(), reason, ops.actorName(principal), findingId);
		return detail(m);
	}

	/** A check someone did on another website. */
	@Transactional
	public PersonDetail record(UserPrincipal principal, UUID staffId, RecordRequest r) {
		StaffMember m = person(principal, staffId);
		if (r == null || r.source() == null || !BY_HAND.containsKey(r.source()) || r.result() == null || !Set.of("CLEAR", "FOUND").contains(r.result())) {
			throw ApiException.badRequest("Choose what you checked and the result.");
		}
		past(r.checkedOn());
		String note = OpsSupport.clean(r.note());
		if ("FOUND".equals(r.result()) && note == null) {
			throw ApiException.badRequest("Write what you found.");
		}
		String name = BY_HAND.get(r.source());
		insert(m, r.source(), r.result(), note, null, null, ops.actorName(principal), r.checkedOn().equals(LocalDate.now()) ? Instant.now() : r.checkedOn().atTime(12, 0).toInstant(ZoneOffset.UTC));
		// An older check that is added later does not change what the newest one says
		LocalDate newest = jdbc.queryForObject("SELECT MAX(checked_at) FROM ops_checks WHERE staff_id = ? AND source = ?", Timestamp.class, staffId, r.source()).toInstant().atZone(ZoneOffset.UTC).toLocalDate();
		if (!r.checkedOn().isBefore(newest)) {
			sync(m, r.source(), "CLEAR".equals(r.result()) ? List.of() : List.of(new Found(uuid(r.checkedOn() + "|" + note), name + " check found a problem", note, "CONFIRMED")));
		}
		return detail(m);
	}

	/* ── CAQH ───────────────────────────────────────────────────────── */

	static LocalDate caqhDue(StaffMember m) {
		return m.getCaqhAttestedOn() == null ? null : m.getCaqhAttestedOn().plusDays(m.getCaqhCycleDays());
	}

	static CaqhDates caqh(StaffMember m) {
		return new CaqhDates(m.getCaqhId(), m.getCaqhAttestedOn(), caqhDue(m), m.getCaqhCycleDays());
	}

	@Transactional
	public PersonDetail attest(UserPrincipal principal, UUID staffId, CaqhRequest r) {
		StaffMember m = person(principal, staffId);
		attest(m, r, ops.actorName(principal));
		return detail(m);
	}

	/** Saves the day the provider confirmed their CAQH profile. */
	void attest(StaffMember m, CaqhRequest r, String by) {
		if (!m.isProvider() || m.getCaqhId() == null) {
			throw ApiException.badRequest("Add the CAQH ID to the profile first.");
		}
		past(r == null ? null : r.attestedOn());
		m.setCaqhAttestedOn(r.attestedOn());
		m.setCaqhCycleDays(r.illinois() ? 180 : 120);
		staff.saveAndFlush(m);
		insert(m, CAQH, "ATTESTED", "Attested on " + DATE.format(r.attestedOn()) + ", next due " + DATE.format(caqhDue(m)), null, null, by, Instant.now());
	}

	/** Tomorrow is allowed, because the server can be a day behind the person's own date. */
	private static void past(LocalDate day) {
		if (day == null) {
			throw ApiException.badRequest("Choose the date.");
		}
		if (day.isAfter(LocalDate.now(ZoneOffset.UTC).plusDays(1)) || day.isBefore(LocalDate.now().minusYears(10))) {
			throw ApiException.badRequest("The date can't be in the future or more than 10 years ago.");
		}
	}
}
