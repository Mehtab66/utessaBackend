package com.crm.crm_backend.operations.application;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.automations.application.Automation;
import com.crm.crm_backend.automations.application.AutomationMessages;
import com.crm.crm_backend.automations.application.AutomationStore;
import com.crm.crm_backend.crm.application.InsuranceService;
import com.crm.crm_backend.operations.domain.EmploymentStatus;
import com.crm.crm_backend.operations.domain.OpsFile;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.domain.TrackerRow;
import com.crm.crm_backend.operations.domain.TrackerTab;
import com.crm.crm_backend.operations.infrastructure.OpsFileRepository;
import com.crm.crm_backend.operations.infrastructure.PrivilegeRepository;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.operations.infrastructure.TrackerRowRepository;
import com.crm.crm_backend.operations.infrastructure.TrackerTabRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.shared.validation.ContactChecks;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Everything an insurance application asks about one provider, and what is still missing. What Utessa already keeps (the
 * profile, education, malpractice, privileges, documents) is read from there and never asked again. The provider fills in
 * the rest in My profile, or the office does it for them. Only disclosure answers are always the provider's own.
 */
@Service
public class ApplicationFile {

	static final String WORK = "WORK";
	static final String GAP = "GAP";
	static final String REFERENCE = "REFERENCE";
	private static final String DETAILS = "DETAILS";
	/** Payers look back five years. Rules about gaps differ, so the strict one is used: more than 30 days. */
	private static final int YEARS_BACK = 5;
	private static final int GAP_DAYS = 30;
	private static final int REFERENCES_NEEDED = 3;
	private static final int MAX_ENTRIES = 60;

	private static final Map<String, Set<String>> FIELDS = Map.of(
			WORK, Set.of("employer", "title", "from", "to", "street", "city", "state", "zip", "phone", "contact", "reason"),
			GAP, Set.of("from", "to", "explanation"),
			REFERENCE, Set.of("name", "title", "organization", "relationship", "phone", "email", "knownSince"),
			DETAILS, Set.of("otherNames", "gender", "birthCity", "birthState", "birthCountry", "medicareNumber", "medicaidNumber", "newPatients", "admitting", "covering", "noDea",
					"suffix", "licenseIssued", "licenseCompact", "deaIssued", "deaState", "boardNumber", "boardIssued"));
	/** Details that are dates. */
	private static final Map<String, String> DETAIL_DATES = Map.of("licenseIssued", "license started", "deaIssued", "DEA registration started", "boardIssued", "board certificate started");

	/** Highest first. */
	private static final List<String> DEGREES = List.of("edoc", "emast", "ebach");
	private static final String TRAINING = "eres";
	private static final String MALPRACTICE = "mal";
	private static final List<String> TABS = List.of("ebach", "emast", "edoc", TRAINING, MALPRACTICE);
	/** Filled in by the office after it asked the school. */
	private static final Set<String> OFFICE_FIELDS = Set.of("ver", "verBy");

	private record Basic(String key, String label, String type, Function<StaffMember, Object> get, BiConsumer<StaffMember, String> set) {
	}

	private static Basic text(String key, String label, int max, Function<StaffMember, Object> get, BiConsumer<StaffMember, String> set) {
		return new Basic(key, label, "text", get, (m, v) -> {
			if (v.length() > max) {
				throw ApiException.badRequest(label + " is too long.");
			}
			set.accept(m, v);
		});
	}

	private static Basic date(String key, String label, Function<StaffMember, Object> get, BiConsumer<StaffMember, LocalDate> set) {
		return new Basic(key, label, "date", get, (m, v) -> set.accept(m, day(v, label)));
	}

	private static final List<Basic> BASICS = List.of(
			date("dateOfBirth", "Date of birth", StaffMember::getDateOfBirth, (m, d) -> {
				if (d.isAfter(LocalDate.now().minusYears(16))) {
					throw ApiException.badRequest("Check the date of birth.");
				}
				m.setDateOfBirth(d);
			}),
			text("street", "Home street address", 200, StaffMember::getStreet, StaffMember::setStreet),
			text("city", "City", 100, StaffMember::getCity, StaffMember::setCity),
			new Basic("state", "State", "state", StaffMember::getState, (m, v) -> m.setState(state(v))),
			text("zip", "ZIP", 20, StaffMember::getZip, StaffMember::setZip),
			text("mobilePhone", "Mobile phone", 50, StaffMember::getMobilePhone, StaffMember::setMobilePhone),
			text("email", "Work email", 255, StaffMember::getEmail, StaffMember::setEmail),
			text("npi", "NPI", 20, StaffMember::getNpi, (m, v) -> {
				if (!InsuranceService.validNpi(v)) {
					throw ApiException.badRequest("The NPI is not valid.");
				}
				m.setNpi(v);
			}),
			text("taxonomyCode", "Taxonomy code", 50, StaffMember::getTaxonomyCode, StaffMember::setTaxonomyCode),
			text("specialty", "Specialty", 150, StaffMember::getSpecialty, StaffMember::setSpecialty),
			text("caqhId", "CAQH ID", 50, StaffMember::getCaqhId, StaffMember::setCaqhId),
			text("licenseNumber", "State license number", 100, StaffMember::getLicenseNumber, StaffMember::setLicenseNumber),
			new Basic("licenseState", "State that gave the license", "state", StaffMember::getLicenseState, (m, v) -> m.setLicenseState(state(v))),
			date("licenseExpiresOn", "License expires", StaffMember::getLicenseExpiresOn, StaffMember::setLicenseExpiresOn),
			text("deaNumber", "DEA number", 50, StaffMember::getDeaNumber, StaffMember::setDeaNumber),
			date("deaExpiresOn", "DEA expires", StaffMember::getDeaExpiresOn, StaffMember::setDeaExpiresOn),
			text("boardName", "Certifying board", 150, StaffMember::getBoardName, StaffMember::setBoardName));

	/** One thing an application needs. {@code section} is where to add it. */
	public record Item(String section, String label, boolean done) {
	}

	/** {@code value} is masked for the DEA number. */
	public record BasicField(String key, String label, String type, String value) {
	}

	public record Entry(UUID id, Map<String, Object> vals, String updatedBy, Instant updatedAt) {
	}

	/** Time without work or training. {@code current}: it lasts until today. */
	public record Gap(LocalDate from, LocalDate to, long days, boolean current, UUID explanationId, String explanation) {
	}

	/** {@code locked}: the office verified it, so only the office can change it. */
	public record RecordRow(UUID id, Map<String, Object> vals, boolean locked) {
	}

	public record Records(UUID tabId, String code, String name, List<Map<String, Object>> fields, List<RecordRow> rows) {
	}

	public record Place(UUID id, String name, String group, String address, boolean active, boolean chosen, boolean primary) {
	}

	public record View(UUID staffId, String name, int percent, List<Item> items, List<BasicField> basics, Map<String, Object> details, List<Entry> work, List<Gap> gaps,
			List<Entry> references, List<Records> records, List<Place> locations, boolean admitsKnown, Disclosures.State disclosure, boolean hasLogin, boolean canReadDisclosures) {
	}

	/** One provider in the list of all files. */
	public record Summary(UUID staffId, String name, int percent, List<String> missing, boolean hasLogin) {
	}

	public record EntryRequest(String kind, Map<String, Object> vals) {
	}

	public record RowRequest(UUID tabId, Map<String, Object> vals) {
	}

	public record LocationsRequest(List<UUID> ids, UUID primaryId) {
	}

	public record Reminded(boolean emailed) {
	}

	/** Whether the two parts of the file that count in compliance are done. */
	record History(boolean work, boolean references) {
	}

	/** Everything stored about one provider that the file is built from. */
	private record Stored(Map<String, List<Entry>> entries, List<TrackerRow> rows, List<OpsFile> files, Set<UUID> locations, UUID primary, boolean admits, Disclosures.State disclosure) {
	}

	private final OpsSupport ops;
	private final OpsDefaultsService defaults;
	private final PracticeGroups groups;
	private final Disclosures disclosures;
	private final CredentialHistory history;
	private final StaffMemberRepository staff;
	private final TrackerTabRepository tabs;
	private final TrackerRowRepository rows;
	private final OpsFileRepository files;
	private final PrivilegeRepository privileges;
	private final AutomationStore automations;
	private final AutomationMessages messages;
	private final JdbcTemplate jdbc;
	private final ObjectMapper json;

	public ApplicationFile(OpsSupport ops, OpsDefaultsService defaults, PracticeGroups groups, Disclosures disclosures, CredentialHistory history, StaffMemberRepository staff,
			TrackerTabRepository tabs, TrackerRowRepository rows, OpsFileRepository files, PrivilegeRepository privileges, AutomationStore automations,
			AutomationMessages messages, JdbcTemplate jdbc, ObjectMapper json) {
		this.ops = ops;
		this.defaults = defaults;
		this.groups = groups;
		this.disclosures = disclosures;
		this.history = history;
		this.staff = staff;
		this.tabs = tabs;
		this.rows = rows;
		this.files = files;
		this.privileges = privileges;
		this.automations = automations;
		this.messages = messages;
		this.jdbc = jdbc;
		this.json = json;
	}

	/* ── Whose file ─────────────────────────────────────────────────── */

	/** The provider record of the signed-in person. */
	@Transactional(readOnly = true)
	public StaffMember own(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, "dash");
		return staff.findByOrganizationIdAndUserId(p.organizationId(), p.userId()).filter(StaffMember::isProvider)
				.orElseThrow(() -> ApiException.notFound("Your login is not linked to a provider record."));
	}

	/** A provider of the practice, for people who manage credentialing. */
	@Transactional(readOnly = true)
	public StaffMember provider(UserPrincipal p, UUID staffId) {
		ops.require(p, OpsSupport.CREDS);
		StaffMember m = ops.staff(staffId);
		if (!m.isProvider()) {
			throw ApiException.notFound("Provider not found.");
		}
		return m;
	}

	/* ── Reading ────────────────────────────────────────────────────── */

	@Transactional
	public View view(UserPrincipal p, StaffMember m) {
		UUID org = m.getOrganizationId();
		defaults.ensureTrackers(org);
		LocalDate today = LocalDate.now();
		Map<String, TrackerTab> byCode = tabs(org);
		Stored s = load(org, m.getId()).getOrDefault(m.getId(), empty());
		List<Gap> gaps = gaps(s, byCode, today);
		List<Item> items = items(m, s, byCode, gaps, today);
		List<Records> records = TABS.stream().map(byCode::get).filter(Objects::nonNull).map(t -> {
			List<Map<String, Object>> fields = t.getFields().stream().filter(f -> askable(f)).toList();
			Set<String> keys = fields.stream().map(f -> String.valueOf(f.get("id"))).collect(Collectors.toSet());
			return new Records(t.getId(), t.getCode(), t.getName(), fields, s.rows().stream().filter(r -> r.getTabId().equals(t.getId())).map(r -> {
				Map<String, Object> vals = new LinkedHashMap<>(r.getVals());
				vals.keySet().retainAll(keys);
				return new RecordRow(r.getId(), vals, verified(r));
			}).toList());
		}).toList();
		List<Place> places = groups.allLocations(org).stream().filter(l -> l.active() || s.locations().contains(l.id())).map(l -> new Place(l.id(), l.name(), l.groupName(),
				Stream.of("street", "suite", "city", "state", "zip").map(l.vals()::get).filter(Objects::nonNull).map(Object::toString).collect(Collectors.joining(", ")),
				l.active(), s.locations().contains(l.id()), l.id().equals(s.primary()))).toList();
		return new View(m.getId(), OpsSupport.displayName(m), percent(items), items,
				BASICS.stream().map(b -> new BasicField(b.key(), b.label(), b.type(), shown(b, m))).toList(),
				details(s), entries(s, WORK), gaps, entries(s, REFERENCE), records, places, s.admits(), s.disclosure(),
				m.getUserId() != null && automations.member(org, m.getUserId()) != null,
				ops.has(p, OpsSupport.CREDS) && ops.has(p, Disclosures.PERMISSION));
	}

	/** One saved record with its labels. */
	record FactRecord(String title, List<PayerForms.Answer> answers) {
	}

	/** What a form can be filled from. {@code places}: the main one first. {@code attached}: files that are a document because of the record they belong to. */
	record Facts(StaffMember member, Map<String, Object> details, String school, LocalDate graduated, List<PracticeGroups.LocationResponse> places, List<Map<String, Object>> work,
			List<Map<String, Object>> references, List<FactRecord> records, Map<UUID, String> attached, Map<String, Object> degree, List<Map<String, Object>> training,
			Map<String, Object> malpractice, List<Map<String, Object>> gaps) {
	}

	/** Only for callers that checked the permission. */
	Facts facts(StaffMember m) {
		UUID org = m.getOrganizationId();
		Map<String, TrackerTab> byCode = tabs(org);
		Stored s = load(org, m.getId()).getOrDefault(m.getId(), empty());
		TrackerRow degree = DEGREES.stream().map(byCode::get).filter(Objects::nonNull)
				.flatMap(t -> s.rows().stream().filter(r -> r.getTabId().equals(t.getId()) && !blank(r.getVals().get("school")))).findFirst().orElse(null);
		List<PracticeGroups.LocationResponse> places = groups.allLocations(org).stream().filter(l -> l.active() && s.locations().contains(l.id()))
				.sorted(Comparator.comparing(l -> !l.id().equals(s.primary()))).toList();
		List<FactRecord> records = new ArrayList<>();
		TABS.stream().map(byCode::get).filter(Objects::nonNull).forEach(t -> s.rows().stream().filter(r -> r.getTabId().equals(t.getId())).forEach(r -> records.add(new FactRecord(t.getName(),
				t.getFields().stream().filter(f -> askable(f) && !blank(r.getVals().get(String.valueOf(f.get("id")))))
						.map(f -> new PayerForms.Answer(String.valueOf(f.get("label")), String.valueOf(r.getVals().get(String.valueOf(f.get("id")))))).toList()))));
		Map<UUID, String> papers = new HashMap<>();
		s.files().forEach(f -> {
			String type = attached(f, s, byCode);
			if (type != null) {
				papers.put(f.getId(), type);
			}
		});
		return new Facts(m, details(s), degree == null ? null : String.valueOf(degree.getVals().get("school")), degree == null ? null : day(degree, "grad"), places,
				entries(s, WORK).stream().map(Entry::vals).toList(), entries(s, REFERENCE).stream().map(Entry::vals).toList(), records.stream().filter(r -> !r.answers().isEmpty()).toList(), papers,
				degree == null ? Map.of() : degree.getVals(), rows(s, byCode.get(TRAINING)),
				rows(s, byCode.get(MALPRACTICE)).stream().max(Comparator.comparing(v -> String.valueOf(v.getOrDefault("exp", "")))).orElse(Map.of()), entries(s, GAP).stream().map(Entry::vals).toList());
	}

	private static List<Map<String, Object>> rows(Stored s, TrackerTab tab) {
		return tab == null ? List.of() : s.rows().stream().filter(r -> r.getTabId().equals(tab.getId())).map(TrackerRow::getVals).toList();
	}

	/** How far every working provider is. */
	@Transactional
	public List<Summary> all(UserPrincipal p) {
		ops.require(p, OpsSupport.CREDS);
		UUID org = ops.orgId();
		defaults.ensureTrackers(org);
		LocalDate today = LocalDate.now();
		Map<String, TrackerTab> byCode = tabs(org);
		Map<UUID, Stored> stored = load(org, null);
		return staff.findByOrganizationIdAndProviderOrderByLastNameAscFirstNameAsc(org, true).stream().filter(m -> m.getStatus() != EmploymentStatus.INACTIVE).map(m -> {
			Stored s = stored.getOrDefault(m.getId(), empty());
			List<Item> items = items(m, s, byCode, gaps(s, byCode, today), today);
			return new Summary(m.getId(), OpsSupport.displayName(m), percent(items), items.stream().filter(i -> !i.done()).map(Item::label).toList(), m.getUserId() != null);
		}).toList();
	}

	/** Work history and references of every provider who has something on file. Only reads. */
	Map<UUID, History> histories(UUID org, LocalDate today) {
		Map<String, TrackerTab> byCode = tabs(org);
		Map<UUID, History> out = new HashMap<>();
		load(org, null).forEach((id, s) -> out.put(id, new History(workDone(s, byCode, gaps(s, byCode, today)), references(s) >= REFERENCES_NEEDED)));
		return out;
	}

	private Map<String, TrackerTab> tabs(UUID org) {
		return tabs.findByOrganizationIdAndScopeOrderBySortOrderAscNameAsc(org, "PROVIDER").stream().filter(t -> !t.isHidden() && t.getCode() != null)
				.collect(Collectors.toMap(TrackerTab::getCode, t -> t, (a, b) -> a));
	}

	private static Stored empty() {
		return new Stored(new HashMap<>(), new ArrayList<>(), new ArrayList<>(), new HashSet<>(), null, false, null);
	}

	/** By provider. {@code only} is one of them, or null for all. */
	private Map<UUID, Stored> load(UUID org, UUID only) {
		Map<UUID, Map<String, List<Entry>>> entries = new HashMap<>();
		jdbc.query("SELECT * FROM ops_application_entries WHERE organization_id = ? AND (?::uuid IS NULL OR staff_id = ?) ORDER BY created_at, id", rs -> {
			entries.computeIfAbsent(rs.getObject("staff_id", UUID.class), k -> new HashMap<>()).computeIfAbsent(rs.getString("kind"), k -> new ArrayList<>())
					.add(new Entry(rs.getObject("id", UUID.class), read(rs.getString("vals")), rs.getString("updated_by"), rs.getTimestamp("updated_at").toInstant()));
		}, org, only, only);
		Map<UUID, Set<UUID>> places = new HashMap<>();
		Map<UUID, UUID> primary = new HashMap<>();
		jdbc.query("SELECT staff_id, location_id, is_primary FROM ops_provider_locations WHERE organization_id = ? AND (?::uuid IS NULL OR staff_id = ?)", rs -> {
			UUID id = rs.getObject("staff_id", UUID.class);
			UUID place = rs.getObject("location_id", UUID.class);
			places.computeIfAbsent(id, k -> new HashSet<>()).add(place);
			if (rs.getBoolean("is_primary")) {
				primary.put(id, place);
			}
		}, org, only, only);
		Map<UUID, List<TrackerRow>> records = (only == null ? rows.findByOrganizationId(org) : rows.findByOrganizationIdAndStaffIdOrderByCreatedAtAsc(org, only))
				.stream().collect(Collectors.groupingBy(TrackerRow::getStaffId));
		Map<UUID, List<OpsFile>> docs = (only == null ? files.findByOrganizationIdAndSpaceOrderByCreatedAtDesc(org, "VAULT") : files.findByOrganizationIdAndStaffIdOrderByCreatedAtDesc(org, only))
				.stream().filter(f -> f.getStaffId() != null && "VAULT".equals(f.getSpace())).collect(Collectors.groupingBy(OpsFile::getStaffId));
		Set<UUID> admits = privileges.findByOrganizationId(org).stream().filter(x -> "Granted".equals(x.getStatus())).map(x -> x.getStaffId()).collect(Collectors.toSet());
		Map<UUID, Disclosures.State> states = disclosures.states(org, only);
		Map<UUID, Stored> out = new HashMap<>();
		Stream.of(entries.keySet(), places.keySet(), records.keySet(), docs.keySet(), admits, states.keySet()).flatMap(Set::stream).distinct().forEach(id -> out.put(id,
				new Stored(entries.getOrDefault(id, Map.of()), records.getOrDefault(id, List.of()), docs.getOrDefault(id, List.of()), places.getOrDefault(id, Set.of()),
						primary.get(id), admits.contains(id), states.get(id))));
		return out;
	}

	/* ── What is missing ────────────────────────────────────────────── */

	private List<Item> items(StaffMember m, Stored s, Map<String, TrackerTab> byCode, List<Gap> gaps, LocalDate today) {
		List<Item> out = new ArrayList<>();
		Map<String, Object> d = details(s);
		boolean noDea = Boolean.TRUE.equals(d.get("noDea"));
		for (Basic b : BASICS) {
			if (b.key().startsWith("dea") && noDea && b.get().apply(m) == null || "boardName".equals(b.key()) && !"Board certified".equals(m.getBoardStatus())) {
				continue;
			}
			out.add(new Item("basics", b.label(), !blank(b.get().apply(m))));
		}
		out.add(new Item("details", "Gender", !blank(d.get("gender"))));
		out.add(new Item("details", "Place of birth", !blank(d.get("birthCity")) && !blank(d.get("birthCountry"))));
		out.add(new Item("details", "Accepting new patients", !blank(d.get("newPatients"))));
		out.add(new Item("details", "Hospital admitting arrangement", s.admits() || !blank(d.get("admitting"))));
		List<TrackerTab> degrees = DEGREES.stream().map(byCode::get).filter(Objects::nonNull).toList();
		if (!degrees.isEmpty()) {
			out.add(new Item("education", "Education", degrees.stream().anyMatch(t -> s.rows().stream().anyMatch(r -> r.getTabId().equals(t.getId()) && day(r, "grad") != null))));
		}
		out.add(new Item("work", "Work history of the last 5 years", workDone(s, byCode, gaps)));
		out.add(new Item("references", REFERENCES_NEEDED + " professional references", references(s) >= REFERENCES_NEEDED));
		TrackerTab mal = byCode.get(MALPRACTICE);
		if (mal != null) {
			out.add(new Item("malpractice", "Current malpractice policy", s.rows().stream().anyMatch(r -> r.getTabId().equals(mal.getId()) && day(r, "exp") != null && !day(r, "exp").isBefore(today))));
		}
		out.add(new Item("locations", "Practice location", !s.locations().isEmpty()));
		out.add(new Item("disclosure", "Disclosure questions confirmed", s.disclosure() != null && s.disclosure().done()));
		List<String> docs = new ArrayList<>(List.of("Curriculum vitae (CV)", "License copy", "Professional school diploma (MD, DO, NP, PA)", "Malpractice certificate of insurance (COI)"));
		if (!blank(m.getDeaNumber())) {
			docs.add("DEA certificate");
		}
		docs.forEach(type -> out.add(new Item("documents", type, s.files().stream().anyMatch(f -> (type.equals(f.getDocType()) || type.equals(attached(f, s, byCode)))
				&& (f.getExpiresOn() == null || !f.getExpiresOn().isBefore(today))))));
		return out;
	}

	/** A diploma or insurance certificate that was attached to its record is that document: nobody uploads it twice. */
	private static String attached(OpsFile f, Stored s, Map<String, TrackerTab> byCode) {
		String[] ref = f.getLinkRef() == null ? new String[0] : f.getLinkRef().split(":");
		if (ref.length != 3 || !"row".equals(ref[0])) {
			return null;
		}
		String code = s.rows().stream().filter(r -> r.getId().toString().equals(ref[1])).findFirst()
				.flatMap(r -> byCode.values().stream().filter(t -> t.getId().equals(r.getTabId())).findFirst()).map(TrackerTab::getCode).orElse("");
		return MALPRACTICE.equals(code) && "coi".equals(ref[2]) ? "Malpractice certificate of insurance (COI)"
				: ("edoc".equals(code) || "emast".equals(code)) && "dip".equals(ref[2]) ? "Professional school diploma (MD, DO, NP, PA)" : null;
	}

	private static int percent(List<Item> items) {
		// Never 100 while something is missing
		return (int) (items.stream().filter(Item::done).count() * 100 / items.size());
	}

	private static long references(Stored s) {
		return entries(s, REFERENCE).size();
	}

	private boolean workDone(Stored s, Map<String, TrackerTab> byCode, List<Gap> gaps) {
		boolean any = !entries(s, WORK).isEmpty() || !entries(s, GAP).isEmpty() || !training(s, byCode).isEmpty();
		return any && gaps.stream().allMatch(g -> g.explanation() != null);
	}

	private record Span(LocalDate from, LocalDate to) {
	}

	private static List<Span> training(Stored s, Map<String, TrackerTab> byCode) {
		TrackerTab t = byCode.get(TRAINING);
		return t == null ? List.of() : s.rows().stream().filter(r -> r.getTabId().equals(t.getId()) && day(r, "from") != null).map(r -> new Span(day(r, "from"), day(r, "to"))).toList();
	}

	/** Months without work or training in the last five years, or since the provider finished school when that is later. */
	private static List<Gap> gaps(Stored s, Map<String, TrackerTab> byCode, LocalDate today) {
		List<Span> spans = new ArrayList<>(training(s, byCode));
		entries(s, WORK).forEach(e -> spans.add(new Span(ComplianceService.date(e.vals().get("from")), ComplianceService.date(e.vals().get("to")))));
		spans.sort(Comparator.comparing(Span::from));
		LocalDate start = today.minusYears(YEARS_BACK);
		LocalDate graduated = DEGREES.stream().map(byCode::get).filter(Objects::nonNull)
				.map(t -> s.rows().stream().filter(r -> r.getTabId().equals(t.getId())).map(r -> day(r, "grad")).filter(Objects::nonNull).min(Comparator.naturalOrder()).orElse(null))
				.filter(Objects::nonNull).findFirst().orElse(null);
		if (graduated != null) {
			LocalDate since = !spans.isEmpty() && spans.get(0).from().isBefore(graduated) ? spans.get(0).from() : graduated;
			start = since.isAfter(start) ? since : start;
		}
		List<Entry> explained = entries(s, GAP);
		// Nothing entered yet: that is one thing to do, not a gap of five years
		if (spans.isEmpty() && explained.isEmpty() && (graduated == null || graduated.isBefore(today.minusYears(YEARS_BACK)))) {
			return List.of();
		}
		List<Gap> out = new ArrayList<>();
		LocalDate covered = start;
		for (Span x : spans) {
			LocalDate from = x.from().isAfter(today) ? today : x.from();
			gap(out, covered, from, false, explained);
			LocalDate to = x.to() == null || x.to().isAfter(today) ? today : x.to();
			covered = to.isAfter(covered) ? to : covered;
		}
		gap(out, covered, today, true, explained);
		return out;
	}

	private static void gap(List<Gap> out, LocalDate from, LocalDate to, boolean current, List<Entry> explained) {
		long days = ChronoUnit.DAYS.between(from, to);
		if (days <= GAP_DAYS) {
			return;
		}
		// The start moves with the five years, and an open gap grows, so an explanation has to cover the gap, not match it
		Entry e = explained.stream().filter(x -> {
			LocalDate a = ComplianceService.date(x.vals().get("from"));
			LocalDate b = ComplianceService.date(x.vals().get("to"));
			return !a.isAfter(from) && (b == null || !b.isBefore(to));
		}).findFirst().orElse(null);
		out.add(new Gap(from, to, days, current, e == null ? null : e.id(), e == null ? null : String.valueOf(e.vals().get("explanation"))));
	}

	/* ── Writing ────────────────────────────────────────────────────── */

	/** Fills in what is empty on the record. What is there already changes only in "Edit details". */
	@Transactional
	public void basics(StaffMember given, Map<String, String> values, String by) {
		StaffMember m = staff.findByIdAndOrganizationId(given.getId(), given.getOrganizationId()).orElseThrow();
		Map<String, String> before = CredentialHistory.snapshot(m);
		String deaBefore = m.getDeaNumber();
		List<String> added = new ArrayList<>();
		for (Basic b : BASICS) {
			String v = values == null ? null : OpsSupport.clean(values.get(b.key()));
			if (v == null) {
				continue;
			}
			if (!blank(b.get().apply(m))) {
				throw ApiException.conflict(b.label() + " is already on file. To correct it, ask the person who manages credentialing.");
			}
			if ("npi".equals(b.key())) {
				staff.findByOrganizationIdAndNpi(m.getOrganizationId(), v).ifPresent((other) -> {
					if (!other.getId().equals(m.getId())) {
						throw ApiException.badRequest("This NPI is already registered.");
					}
				});
			}
			b.set().accept(m, v);
			added.add(b.label());
		}
		if (added.isEmpty()) {
			throw ApiException.badRequest("Nothing to save.");
		}
		history.save(m, before, deaBefore, by);
		staff.save(m);
	}

	@Transactional
	public void details(StaffMember m, Map<String, Object> given, String by) {
		Map<String, Object> vals = PracticeGroups.clean(given, FIELDS.get(DETAILS));
		DETAIL_DATES.forEach((k, label) -> {
			if (vals.containsKey(k)) {
				day(vals.get(k).toString(), label);
			}
		});
		jdbc.update("""
				INSERT INTO ops_application_entries (id, organization_id, staff_id, kind, vals, updated_by) VALUES (?, ?, ?, 'DETAILS', ?::jsonb, ?)
				ON CONFLICT (staff_id) WHERE kind = 'DETAILS' DO UPDATE SET vals = EXCLUDED.vals, updated_by = EXCLUDED.updated_by, updated_at = NOW()
				""", UUID.randomUUID(), m.getOrganizationId(), m.getId(), write(vals), by);
		history.record(m, "Application details", null, "updated", by);
	}

	/** Adds or changes a job, an explanation of a gap or a reference. */
	@Transactional
	public void entry(StaffMember m, UUID id, EntryRequest r, String by) {
		if (r.kind() == null || DETAILS.equals(r.kind()) || !FIELDS.containsKey(r.kind())) {
			throw ApiException.badRequest("Unknown kind of record.");
		}
		Map<String, Object> vals = PracticeGroups.clean(r.vals(), FIELDS.get(r.kind()));
		switch (r.kind()) {
			case WORK -> {
				need(vals, "employer", "Enter the employer.");
				need(vals, "title", "Enter the job title.");
				dates(vals);
			}
			case GAP -> {
				need(vals, "explanation", "Explain what you did in this time.");
				dates(vals);
			}
			default -> {
				need(vals, "name", "Enter the name of the reference.");
				need(vals, "relationship", "Enter how this person knows your work.");
				if (!vals.containsKey("phone") && !vals.containsKey("email")) {
					throw ApiException.badRequest("Enter a phone number or an email address.");
				}
				reject(ContactChecks.emailError(str(vals.get("email")), false, "Email"));
				reject(ContactChecks.phoneError(str(vals.get("phone")), false, "Phone", false));
			}
		}
		if (id != null) {
			if (jdbc.update("UPDATE ops_application_entries SET vals = ?::jsonb, updated_by = ?, updated_at = NOW() WHERE id = ? AND staff_id = ? AND organization_id = ? AND kind = ?",
					write(vals), by, id, m.getId(), m.getOrganizationId(), r.kind()) == 0) {
				throw ApiException.notFound("This record no longer exists.");
			}
			history.record(m, r.kind(), "updated", summary(vals), by);
			return;
		}
		Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM ops_application_entries WHERE staff_id = ? AND kind = ?", Integer.class, m.getId(), r.kind());
		if (n != null && n >= MAX_ENTRIES) {
			throw ApiException.badRequest("There are too many records here already.");
		}
		jdbc.update("INSERT INTO ops_application_entries (id, organization_id, staff_id, kind, vals, updated_by) VALUES (?, ?, ?, ?, ?::jsonb, ?)",
				UUID.randomUUID(), m.getOrganizationId(), m.getId(), r.kind(), write(vals), by);
		history.record(m, r.kind(), null, summary(vals), by);
	}

	@Transactional
	public void deleteEntry(StaffMember m, UUID id, String by) {
		if (jdbc.update("DELETE FROM ops_application_entries WHERE id = ? AND staff_id = ? AND organization_id = ? AND kind <> 'DETAILS'", id, m.getId(), m.getOrganizationId()) == 0) {
			throw ApiException.notFound("This record no longer exists.");
		}
		history.record(m, "Application record", "removed", null, by);
	}

	@Transactional
	public void locations(StaffMember m, LocationsRequest r, String by) {
		Set<UUID> ids = new HashSet<>(r.ids() == null ? List.of() : r.ids());
		ids.remove(null);
		Set<UUID> before = new HashSet<>(jdbc.queryForList("SELECT location_id FROM ops_provider_locations WHERE staff_id = ?", UUID.class, m.getId()));
		Set<UUID> allowed = groups.allLocations(m.getOrganizationId()).stream().filter(l -> l.active() || before.contains(l.id())).map(PracticeGroups.LocationResponse::id).collect(Collectors.toSet());
		if (!allowed.containsAll(ids)) {
			throw ApiException.badRequest("Choose locations from the list.");
		}
		UUID primary = ids.contains(r.primaryId()) ? r.primaryId() : ids.size() == 1 ? ids.iterator().next() : null;
		if (!ids.isEmpty() && primary == null) {
			throw ApiException.badRequest("Choose the main location.");
		}
		jdbc.update("DELETE FROM ops_provider_locations WHERE staff_id = ?", m.getId());
		ids.forEach(id -> jdbc.update("INSERT INTO ops_provider_locations (staff_id, location_id, organization_id, is_primary) VALUES (?, ?, ?, ?)", m.getId(), id, m.getOrganizationId(), id.equals(primary)));
		history.record(m, "Practice locations", before.isEmpty() ? null : before.size() + " locations", ids.size() + " locations", by);
	}

	/** Education, training and malpractice policies stay in the trackers. The provider can add to them, but not change a verified one. */
	@Transactional
	public void row(StaffMember m, UUID id, RowRequest r, String by) {
		TrackerTab t = tabs(m.getOrganizationId()).values().stream().filter(x -> x.getId().equals(r.tabId()) && TABS.contains(x.getCode())).findFirst()
				.orElseThrow(() -> ApiException.notFound("This list no longer exists."));
		TrackerRow row = id == null ? new TrackerRow() : ownRow(m, id);
		if (id != null && !row.getTabId().equals(t.getId())) {
			throw ApiException.notFound("This record no longer exists.");
		}
		Map<String, Object> vals = new HashMap<>(row.getVals());
		for (Map<String, Object> f : t.getFields()) {
			if (!askable(f)) {
				continue;
			}
			String key = String.valueOf(f.get("id"));
			Object v = r.vals() == null ? null : r.vals().get(key);
			boolean none = blank(v);
			if (none && Boolean.TRUE.equals(f.get("required"))) {
				throw ApiException.badRequest("Please complete: " + f.get("label"));
			}
			if (none) {
				vals.remove(key);
				continue;
			}
			if (v.toString().length() > 2000) {
				throw ApiException.badRequest(f.get("label") + " is too long.");
			}
			if ("date".equals(f.get("type")) || "expiry".equals(f.get("type"))) {
				LocalDate parsed = day(v.toString(), String.valueOf(f.get("label")));
				if ("grad".equals(key)) {
					reject(ContactChecks.notFutureDateError(parsed, "Graduation date"));
				}
			}
			vals.put(key, v instanceof Number || v instanceof Boolean ? v : v.toString().trim());
		}
		row.setTabId(t.getId());
		row.setStaffId(m.getId());
		row.setVals(vals);
		rows.save(row);
		history.record(m, t.getName(), id == null ? null : "updated", id == null ? "added" : "changed", by);
	}

	@Transactional
	public void deleteRow(StaffMember m, UUID id, String by) {
		TrackerRow row = ownRow(m, id);
		if (tabs(m.getOrganizationId()).values().stream().noneMatch(t -> t.getId().equals(row.getTabId()) && TABS.contains(t.getCode()))) {
			throw ApiException.notFound("This record no longer exists.");
		}
		rows.delete(row);
		history.record(m, "Application record", "removed", null, by);
	}

	private static void reject(String error) {
		if (error != null && !error.isEmpty()) {
			throw ApiException.badRequest(error);
		}
	}

	private static String str(Object v) {
		return v == null ? "" : v.toString();
	}

	private static String summary(Map<String, Object> vals) {
		return vals.values().stream().filter(v -> v != null && !v.toString().isBlank()).map(Object::toString).findFirst().orElse("saved");
	}

	private TrackerRow ownRow(StaffMember m, UUID id) {
		TrackerRow row = rows.findByIdAndOrganizationId(id, m.getOrganizationId()).filter(x -> x.getStaffId().equals(m.getId()))
				.orElseThrow(() -> ApiException.notFound("This record no longer exists."));
		if (verified(row)) {
			throw ApiException.conflict("The office verified this record. Ask the office to correct it.");
		}
		return row;
	}

	/** Asks the provider to finish the file: under their bell, and by email when these emails are on. Once a day at most. */
	@Transactional
	public Reminded remind(UserPrincipal p, StaffMember m) {
		UUID org = m.getOrganizationId();
		AutomationStore.Person to = m.getUserId() == null ? null : automations.member(org, m.getUserId());
		if (to == null) {
			throw ApiException.badRequest("This provider has no login yet. Invite them on the Team page and link the login to this record first.");
		}
		Map<String, List<String>> missing = new LinkedHashMap<>();
		view(p, m).items().stream().filter(i -> !i.done()).forEach(i -> missing.computeIfAbsent(i.section(), k -> new ArrayList<>()).add(i.label()));
		if (missing.isEmpty()) {
			throw ApiException.badRequest("Nothing is missing.");
		}
		if (!automations.firstIn(org, "application-file:" + m.getId(), 1)) {
			throw ApiException.conflict("A reminder already went out today.");
		}
		String title = "Please finish your credentialing file";
		String link = "/app/profile?section=file";
		String list = missing.values().stream().flatMap(List::stream).map(x -> "• " + x).collect(Collectors.joining("\n"));
		messages.alert(org, Automation.CREDENTIALS, to.userId(), title, "Insurance companies need a few more answers from you.", link, false, false);
		boolean email = automations.settings(org, Automation.CREDENTIALS).enabled();
		if (email) {
			messages.email(org, Automation.CREDENTIALS, to, title, "Hi " + to.firstName() + ",\n\nYour practice needs these to enroll you with insurance companies:\n" + list
					+ "\n\nYou can add them in Utessa, a few at a time. What you enter is saved.\n\n— Utessa", "Open my file", link);
		}
		return new Reminded(email);
	}

	/* ── helpers ────────────────────────────────────────────────────── */

	/** Fields the provider is asked. Files are uploaded under Documents, and pay stays private. */
	private static boolean askable(Map<String, Object> f) {
		return !"file".equals(f.get("type")) && !Boolean.TRUE.equals(f.get("sensitive")) && !OFFICE_FIELDS.contains(String.valueOf(f.get("id")));
	}

	private static boolean verified(TrackerRow r) {
		return !blank(r.getVals().get("ver"));
	}

	private static List<Entry> entries(Stored s, String kind) {
		return s.entries().getOrDefault(kind, List.of());
	}

	private static Map<String, Object> details(Stored s) {
		return entries(s, DETAILS).stream().findFirst().map(Entry::vals).orElse(Map.of());
	}

	private static String shown(Basic b, StaffMember m) {
		Object v = b.get().apply(m);
		return blank(v) ? null : "deaNumber".equals(b.key()) ? CredentialHistory.mask(v.toString()) : v.toString();
	}

	private static LocalDate day(TrackerRow r, String field) {
		return ComplianceService.date(r.getVals().get(field));
	}

	private static LocalDate day(String v, String label) {
		LocalDate d = v == null || v.trim().length() != 10 ? null : ComplianceService.date(v);
		if (d == null || d.getYear() < 1900 || d.getYear() > 2200) {
			throw ApiException.badRequest("Check the date: " + label + ".");
		}
		return d;
	}

	private static void dates(Map<String, Object> vals) {
		LocalDate from = day((String) vals.get("from"), "start");
		if (vals.containsKey("to") && day((String) vals.get("to"), "end").isBefore(from)) {
			throw ApiException.badRequest("The end is before the start.");
		}
	}

	private static String state(String v) {
		if (!v.matches("[A-Z]{2}")) {
			throw ApiException.badRequest("Choose the state from the list.");
		}
		return v;
	}

	private static void need(Map<String, Object> vals, String key, String message) {
		if (!vals.containsKey(key)) {
			throw ApiException.badRequest(message);
		}
	}

	private static boolean blank(Object v) {
		return v == null || v.toString().isBlank();
	}

	private Map<String, Object> read(String v) {
		try {
			return json.readValue(v, new TypeReference<>() {
			});
		} catch (JsonProcessingException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private String write(Object v) {
		try {
			return json.writeValueAsString(v);
		} catch (JsonProcessingException ex) {
			throw new IllegalStateException(ex);
		}
	}
}
