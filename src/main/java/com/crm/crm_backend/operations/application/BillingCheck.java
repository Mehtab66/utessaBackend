package com.crm.crm_backend.operations.application;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.billing.application.EntitlementService;
import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.operations.application.PayerMatch.Line;
import com.crm.crm_backend.operations.application.PayerMatch.Match;
import com.crm.crm_backend.operations.application.PayerMatch.PayerRef;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * "Can we bill this visit?": is this provider approved with this patient's insurance on the day of the visit.
 * The one place with the rules, so every booking page gives the same answer. It reads what the practice recorded,
 * never asks the insurer, and never says that a visit will be paid. It only warns.
 */
@Service
public class BillingCheck {

	/** NONE: nothing to say. SETUP: the practice has no approvals recorded yet. UNSURE: Utessa cannot tell. */
	public enum Level { NONE, SETUP, GREEN, YELLOW, RED, UNSURE }

	/** {@code providerId} is known for a saved visit; otherwise the name decides. {@code insurance} as written on the record. */
	public record Ask(UUID providerId, String providerName, String insurance, String plan, LocalDate visitOn, String location) {
	}

	/** {@code name}: as the provider lists write it. {@code label}: without the title, for sentences. */
	public record Approved(String name, String label) {
	}

	/** {@code detail}: only for people who may open credentialing. {@code updatedOn}: how old our information is. {@code approved}: others who are. */
	public record Answer(Level level, String message, String detail, LocalDate updatedOn, String payer, List<Approved> approved, int moreApproved) {
		static Answer of(Level level, String message) {
			return new Answer(level, message, null, null, null, List.of(), 0);
		}
	}

	/** One booked visit in the list, in words the front desk may see. */
	public record VisitCheck(Level level, String message) {
	}

	/** {@code on} is false when the practice has nothing to check with: no Operations, or no approvals recorded. */
	public record VisitChecks(boolean on, Map<UUID, VisitCheck> visits) {
	}

	/** Booked visits of a provider who is not in network with the patients' insurance. {@code ownerUserId}: who works on that application. */
	public record NotInNetwork(UUID providerId, String provider, UUID payerId, String payer, UUID ownerUserId, int visits, LocalDate first) {
	}

	/** {@code closed}: every provider and payer with a denied or ended application, also without visits. */
	public record Affected(List<NotInNetwork> list, Set<String> closed) {
	}

	/** One open application: booked visits that need it, and the day of the first one. */
	public record Waiting(int visits, LocalDate first) {
	}

	/** {@code on} is false when there is nothing to count with. {@code visits}: a visit that needs two applications counts once. {@code start}: the application to work on first. */
	public record WaitingList(boolean on, int visits, Map<UUID, Waiting> applications, String start) {
	}

	private record Booked(UUID id, Ask ask) {
	}

	/** Everything the practice recorded, read once for many visits. */
	private record Records(List<PayerRef> payers, Map<String, Optional<UUID>> decisions, List<Provider> providers, List<Enrollment> enrollments,
			List<Office> offices, Map<UUID, List<Office>> officesOf, boolean manyStates) {
		boolean empty() {
			return enrollments.stream().allMatch(e -> "Not started".equals(e.status()));
		}
	}

	/** {@code open}: see Verdict. */
	private record Result(Answer answer, Provider provider, PayerRef payer, List<UUID> open) {
		Result(Answer answer, Provider provider, PayerRef payer) {
			this(answer, provider, payer, List.of());
		}
	}

	public record NameToMatch(String name, int patients, UUID suggestedId, String suggestedName) {
	}

	public record MatchedName(String name, UUID payerId, String payerName, int patients, String decidedBy, Instant decidedAt) {
	}

	public record PayerNames(List<NameToMatch> open, List<MatchedName> decided) {
	}

	/** {@code payerId} null: not one of our payers. {@code undo}: forget the choice. */
	public record NameDecision(String name, UUID payerId, Boolean undo) {
	}

	private record Provider(UUID id, String first, String preferred, String last, String designation, String status) {
		boolean working() {
			return !"INACTIVE".equals(status) && !"SUSPENDED".equals(status);
		}

		String label() {
			return (Objects.toString(first, "") + " " + Objects.toString(last, "")).trim();
		}

		boolean named(String person) {
			return person.contains(" ") && (person.equals(PayerMatch.person(label()))
					|| preferred != null && !preferred.isBlank() && person.equals(PayerMatch.person(preferred + " " + last)));
		}
	}

	private record Enrollment(UUID id, UUID staffId, UUID payerId, String status, String products, String state, UUID groupId, LocalDate effectiveOn,
			LocalDate recredDue, LocalDate updatedOn, UUID ownerUserId) {
	}

	private record Office(String name, UUID groupId, String state) {
	}

	private record Place(String state, UUID groupId) {
	}

	/** {@code open}: applications that are not decided yet and fit this visit. */
	private record Verdict(Level level, String message, String detail, LocalDate updatedOn, List<UUID> open) {
		Verdict(Level level, String message, String detail, LocalDate updatedOn) {
			this(level, message, detail, updatedOn, List.of());
		}

		Verdict waitsFor(List<Enrollment> list) {
			return new Verdict(level, message, detail, updatedOn,
					list.stream().filter(e -> !CLOSED.contains(e.status()) && !"Approved".equals(e.status())).map(Enrollment::id).toList());
		}
	}

	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("MMMM d, uuuu", Locale.US);
	private static final Set<String> CLOSED = Set.of("Denied", "Terminated", "Not participating (by choice)");
	private static final int SHOWN = 4;

	private final JdbcTemplate jdbc;
	private final OpsSupport ops;
	private final EntitlementService entitlements;

	public BillingCheck(JdbcTemplate jdbc, OpsSupport ops, EntitlementService entitlements) {
		this.jdbc = jdbc;
		this.ops = ops;
		this.entitlements = entitlements;
	}

	/* ── The check ──────────────────────────────────────────────────── */

	public Answer check(UUID org, Ask ask, boolean mayOpenCredentialing) {
		if (PayerMatch.noInsurance(ask.insurance()) || !uses(org, BillingModule.OPERATIONS)) {
			return Answer.of(Level.NONE, null);
		}
		Records r = records(org);
		if (r.empty()) {
			// One quiet hint for the person who can fix it, not a warning on every visit
			return mayOpenCredentialing ? Answer.of(Level.SETUP, "Record your payer approvals in Insurance credentialing. Then Utessa checks them for each visit.")
					: Answer.of(Level.NONE, null);
		}
		return check(r, ask, mayOpenCredentialing, true).answer();
	}

	/** The plan has the module and the practice turned it on. Without Operations there are no approvals, so nothing is said. */
	private boolean uses(UUID org, BillingModule module) {
		return entitlements.works(org, module) && Boolean.TRUE.equals(jdbc.queryForObject(
				"SELECT EXISTS (SELECT 1 FROM organization_services WHERE organization_id = ? AND service = ?)", Boolean.class, org, module.key()));
	}

	private Records records(UUID org) {
		List<Office> offices = offices(org);
		return new Records(payers(org), decisions(org), providers(org), enrollments(org), offices, officesOf(org),
				offices.stream().map(Office::state).filter(Objects::nonNull).distinct().count() > 1);
	}

	private static Result check(Records r, Ask ask, boolean mayOpenCredentialing, boolean withOthers) {
		if (PayerMatch.noInsurance(ask.insurance())) {
			return new Result(Answer.of(Level.NONE, null), null, null);
		}
		String written = ask.insurance().trim();
		Match match = PayerMatch.match(written, r.payers(), r.decisions());
		if (match.payer() == null) {
			if (match.notOurs()) {
				return new Result(Answer.of(Level.YELLOW, written + " is not on your payer list, so there is no approval on file."), null, null);
			}
			return new Result(Answer.of(Level.UNSURE, PayerMatch.noName(written) ? "Not sure. Write the name of the insurance company on the patient's record."
					: "Not sure. Utessa does not know which of your payers “" + written + "” is."
							+ (mayOpenCredentialing ? " Choose it in Insurance credentialing, under Names to match." : " Ask your credentialing person to match it.")), null, null);
		}
		PayerRef payer = match.payer();
		String card = written + " " + Objects.toString(ask.plan(), "");
		List<Provider> providers = r.providers();
		List<Enrollment> enrollments = r.enrollments();
		List<Office> offices = r.offices();
		Map<UUID, List<Office>> theirs = r.officesOf();
		boolean manyStates = r.manyStates();
		LocalDate day = ask.visitOn() == null ? LocalDate.now() : ask.visitOn();

		String name = OpsSupport.clean(ask.providerName());
		Provider provider = ask.providerId() != null ? providers.stream().filter(p -> p.id().equals(ask.providerId())).findFirst().orElse(null) : null;
		List<Provider> fits = provider != null || name == null ? List.of() : named(providers, name);
		if (provider == null && fits.size() == 1) {
			provider = fits.get(0);
		}
		Verdict v;
		if (provider != null) {
			v = verdict(provider, payer, enrollments, card, day, place(ask.location(), offices, theirs.get(provider.id())), manyStates);
		} else if (name == null) {
			v = new Verdict(Level.UNSURE, "No provider chosen yet.", null, null);
		} else if (fits.size() > 1) {
			v = new Verdict(Level.UNSURE, "Not sure. Two of your providers are named " + fits.get(0).label() + ".", null, null);
		} else {
			v = new Verdict(Level.UNSURE, "Not sure. " + name + " is not in your provider list.", null, null);
		}
		List<Approved> others = new ArrayList<>();
		if (withOthers && v.level() != Level.GREEN) {
			for (Provider p : providers) {
				if (p.working() && !p.equals(provider)
						&& verdict(p, payer, enrollments, card, day, place(ask.location(), offices, theirs.get(p.id())), manyStates).level() == Level.GREEN) {
					others.add(new Approved(listName(p), p.label()));
				}
			}
		}
		return new Result(new Answer(v.level(), v.message(), mayOpenCredentialing ? v.detail() : null, v.updatedOn(), payer.shortName(),
				others.stream().limit(SHOWN).toList(), Math.max(0, others.size() - SHOWN)), provider, payer, v.open());
	}

	/* ── Visits already booked ──────────────────────────────────────── */

	/** Worked out from today's records each time, so a warning goes away by itself when the approval arrives. */
	public VisitChecks visits(UUID org, Instant from, Instant to, ZoneId zone) {
		if (!uses(org, BillingModule.OPERATIONS)) {
			return new VisitChecks(false, Map.of());
		}
		Records r = records(org);
		if (r.empty()) {
			return new VisitChecks(false, Map.of());
		}
		Map<UUID, VisitCheck> out = new HashMap<>();
		Instant today = LocalDate.now(zone).atStartOfDay(zone).toInstant();
		for (Booked b : booked(org, from.isBefore(today) ? today : from, to, zone, false)) {
			Answer a = check(r, b.ask(), false, false).answer();
			if (a.level() != Level.NONE) {
				out.put(b.id(), new VisitCheck(a.level(), a.message()));
			}
		}
		return new VisitChecks(true, out);
	}

	/** The same for the credentialing page. */
	@Transactional(readOnly = true)
	public WaitingList waiting(UserPrincipal who, String tz) {
		ops.require(who, OpsSupport.CREDS);
		return waiting(ops.orgId(), OpsSupport.zone(tz));
	}

	/** How many booked visits need each open application. Counts the visits that the appointment list shows, from today on. */
	public WaitingList waiting(UUID org, ZoneId zone) {
		WaitingList off = new WaitingList(false, 0, Map.of(), null);
		if (!uses(org, BillingModule.OPERATIONS) || !uses(org, BillingModule.CRM)) {
			return off;
		}
		Records r = records(org);
		if (r.empty()) {
			return off;
		}
		Map<UUID, Waiting> out = new HashMap<>();
		Map<UUID, String> names = new HashMap<>();
		int visits = 0;
		for (Booked b : booked(org, LocalDate.now(zone).atStartOfDay(zone).toInstant(), null, zone, false)) {
			Result x = check(r, b.ask(), false, false);
			visits += x.open().isEmpty() ? 0 : 1;
			for (UUID id : x.open()) {
				// The visits come in order of time, so the first one stays the first
				out.merge(id, new Waiting(1, b.ask().visitOn()), (a, n) -> new Waiting(a.visits() + 1, a.first()));
				names.put(id, x.provider().label() + " (" + x.payer().shortName() + ")");
			}
		}
		String start = out.entrySet().stream().min(Comparator.<Map.Entry<UUID, Waiting>>comparingInt(e -> -e.getValue().visits())
				.thenComparing(e -> e.getValue().first()).thenComparing(e -> names.get(e.getKey()))).map(e -> names.get(e.getKey())).orElse(null);
		return new WaitingList(true, visits, out, start);
	}

	/** Coming visits of providers whose application was denied or ended. Example records do not count. */
	public Affected notInNetwork(UUID org, Instant now, ZoneId zone) {
		Records r = records(org);
		Set<String> closed = r.enrollments().stream().filter(e -> CLOSED.contains(e.status())).map(e -> e.staffId() + ":" + e.payerId()).collect(Collectors.toSet());
		if (closed.isEmpty()) {
			return new Affected(List.of(), closed);
		}
		Map<String, NotInNetwork> out = new LinkedHashMap<>();
		for (Booked b : booked(org, now, null, zone, true)) {
			Result x = check(r, b.ask(), false, false);
			if (x.answer().level() != Level.RED) {
				continue;
			}
			UUID provider = x.provider().id();
			UUID payer = x.payer().id();
			UUID owner = r.enrollments().stream().filter(e -> e.staffId().equals(provider) && e.payerId().equals(payer) && CLOSED.contains(e.status()))
					.map(Enrollment::ownerUserId).filter(Objects::nonNull).findFirst().orElse(null);
			// The visits come in order of time, so the first one stays the first
			out.merge(provider + ":" + payer, new NotInNetwork(provider, x.provider().label(), payer, x.payer().shortName(), owner, 1, b.ask().visitOn()),
					(a, n) -> new NotInNetwork(a.providerId(), a.provider(), a.payerId(), a.payer(), a.ownerUserId(), a.visits() + 1, a.first()));
		}
		return new Affected(List.copyOf(out.values()), closed);
	}

	/** Visits that are still to come, with the insurance as AppointmentService reads it for one visit. */
	private List<Booked> booked(UUID org, Instant from, Instant to, ZoneId zone, boolean realOnly) {
		return jdbc.query("""
				SELECT a.id, a.provider_id, a.provider_name, a.location, a.starts_at, p.insurance_plan,
				  CASE WHEN p.coverage_type = 'SELF_PAY' THEN NULL ELSE COALESCE(NULLIF(TRIM(p.insurance_payer), ''), r.insurance_payer) END AS insurance
				FROM crm_appointments a JOIN crm_patients p ON p.id = a.patient_id AND p.organization_id = a.organization_id
				LEFT JOIN crm_referrals r ON r.id = a.referral_id AND r.organization_id = a.organization_id AND r.patient_id = a.patient_id
				WHERE a.organization_id = ? AND a.status IN ('SCHEDULED', 'CONFIRMED') AND a.appointment_type NOT IN ('CALLBACK', 'MEETING')
				  AND a.starts_at >= ? AND (?::timestamptz IS NULL OR a.starts_at < ?)
				  AND NOT (? AND EXISTS (SELECT 1 FROM crm_sample_records s WHERE s.organization_id = a.organization_id AND s.entity_id IN (a.id, a.patient_id)))
				ORDER BY a.starts_at, a.id
				""", (rs, i) -> new Booked(rs.getObject("id", UUID.class), new Ask(rs.getObject("provider_id", UUID.class), rs.getString("provider_name"),
						rs.getString("insurance"), rs.getString("insurance_plan"), rs.getTimestamp("starts_at").toInstant().atZone(zone).toLocalDate(), rs.getString("location"))),
				org, Timestamp.from(from), to == null ? null : Timestamp.from(to), to == null ? null : Timestamp.from(to), realOnly);
	}

	private static Verdict verdict(Provider p, PayerRef payer, List<Enrollment> all, String card, LocalDate day, Place place, boolean manyStates) {
		String who = p.label();
		String with = payer.shortName();
		List<Enrollment> own = all.stream().filter(e -> e.staffId().equals(p.id()) && e.payerId().equals(payer.id())).toList();
		if (own.isEmpty()) {
			return new Verdict(Level.YELLOW, "No " + with + " application on file for " + who + ".", null, null);
		}
		List<Enrollment> here = own.stream().filter(e -> (e.state() == null || place.state() == null || e.state().equalsIgnoreCase(place.state()))
				&& (e.groupId() == null || place.groupId() == null || e.groupId().equals(place.groupId()))).toList();
		if (here.isEmpty()) {
			String states = own.stream().map(Enrollment::state).filter(Objects::nonNull).distinct().sorted().collect(Collectors.joining(", "));
			boolean state = own.stream().allMatch(e -> e.state() != null && place.state() != null && !e.state().equalsIgnoreCase(place.state()));
			return new Verdict(Level.YELLOW, state ? who + "’s " + with + " application is for " + states + ", and this office is in " + place.state() + "."
					: who + "’s " + with + " application is for another practice group than this office.", statuses(own), latest(own));
		}
		Set<Line> cardLines = PayerMatch.lines(card);
		Set<String> cardNets = PayerMatch.networks(card);
		List<Enrollment> plan = here.stream().filter(e -> {
			Set<String> nets = PayerMatch.networks(e.products());
			return PayerMatch.covers(linesOf(e, payer), cardLines) && (nets.isEmpty() || cardNets.isEmpty() || nets.stream().anyMatch(cardNets::contains));
		}).toList();
		if (plan.isEmpty()) {
			return new Verdict(Level.YELLOW, who + "’s " + with + " application is for " + products(here, payer) + ". The patient’s insurance looks like another kind of plan.",
					statuses(here), latest(here));
		}
		List<Verdict> found = plan.stream().map(e -> one(e, who, payer, day, place, manyStates, cardLines)).toList();
		long green = found.stream().filter(f -> f.level() == Level.GREEN).count();
		if (green > 0 && green < found.size()) {
			List<Enrollment> ok = new ArrayList<>();
			for (int i = 0; i < plan.size(); i++) {
				if (found.get(i).level() == Level.GREEN) {
					ok.add(plan.get(i));
				}
			}
			return new Verdict(Level.YELLOW, who + " is approved with " + with + " only for " + scope(ok, payer) + ". Check the patient’s plan.", statuses(plan), latest(plan)).waitsFor(plan);
		}
		// The more careful answer: not in network, then not approved yet
		return found.stream().max(Comparator.comparing(f -> f.level() == Level.RED ? 2 : f.level() == Level.YELLOW ? 1 : 0)).map(f -> f.level() == Level.GREEN ? f : f.waitsFor(plan)).orElseThrow();
	}

	private static Verdict one(Enrollment e, String who, PayerRef payer, LocalDate day, Place place, boolean manyStates, Set<Line> cardLines) {
		String with = payer.shortName();
		String detail = "Status: " + e.status();
		if (CLOSED.contains(e.status())) {
			return new Verdict(Level.RED, who + " is not in network with " + with + ".", detail, e.updatedOn());
		}
		if (!"Approved".equals(e.status())) {
			return new Verdict(Level.YELLOW, who + "’s " + with + " application is not approved yet.", detail, e.updatedOn());
		}
		if (e.effectiveOn() == null) {
			return new Verdict(Level.YELLOW, who + " is approved with " + with + ", but the start date is not recorded. Check it before the visit.", detail, e.updatedOn());
		}
		if (e.effectiveOn().isAfter(day)) {
			return new Verdict(Level.YELLOW, who + "’s approval with " + with + " starts on " + DAY.format(e.effectiveOn()) + ", after this visit on " + DAY.format(day) + ".",
					detail, e.updatedOn());
		}
		if (e.recredDue() != null && e.recredDue().isBefore(day)) {
			return new Verdict(Level.YELLOW, who + " is approved with " + with + ", but re-credentialing is due on " + DAY.format(e.recredDue()) + ", before this visit.",
					detail, e.updatedOn());
		}
		String message = who + " is approved with " + with + " since " + DAY.format(e.effectiveOn()) + ".";
		Set<Line> lines = linesOf(e, payer);
		if (cardLines.isEmpty() && !lines.isEmpty() && !lines.contains(Line.COMMERCIAL) || !PayerMatch.networks(e.products()).isEmpty()) {
			message += " This is for " + products(List.of(e), payer) + ", so check the patient’s plan.";
		}
		if (manyStates && e.state() == null && place.state() != null) {
			message += " The state is not recorded on the application.";
		}
		return new Verdict(Level.GREEN, message, null, e.updatedOn());
	}

	private static Set<Line> linesOf(Enrollment e, PayerRef payer) {
		Set<Line> lines = PayerMatch.lines(e.products());
		return lines.isEmpty() ? PayerMatch.lines(payer.type()) : lines;
	}

	private static String products(List<Enrollment> list, PayerRef payer) {
		return list.stream().map(e -> Objects.toString(OpsSupport.clean(e.products()), Objects.toString(payer.type(), "another plan"))).distinct()
				.collect(Collectors.joining(", "));
	}

	/** What tells two applications with one payer apart: the plan, or else the state. */
	private static String scope(List<Enrollment> ok, PayerRef payer) {
		return ok.stream().map(e -> products(List.of(e), payer) + (e.state() == null ? "" : " in " + e.state())).distinct().collect(Collectors.joining(", "));
	}

	private static String statuses(List<Enrollment> list) {
		return "Status: " + list.stream().map(Enrollment::status).distinct().collect(Collectors.joining(", "));
	}

	private static LocalDate latest(List<Enrollment> list) {
		return list.stream().map(Enrollment::updatedOn).filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);
	}

	/** The office of the visit when its name is known; otherwise the provider's own office, when all of them agree. */
	private static Place place(String location, List<Office> all, List<Office> own) {
		String k = PayerMatch.key(location);
		Optional<Office> named = k.isEmpty() ? Optional.empty() : all.stream().filter(o -> PayerMatch.key(o.name()).equals(k)).findFirst();
		List<Office> list = named.map(List::of).orElse(own == null ? List.of() : own);
		Set<String> states = list.stream().map(o -> Objects.toString(o.state(), "")).collect(Collectors.toCollection(TreeSet::new));
		Set<UUID> groups = new HashSet<>();
		list.forEach(o -> groups.add(o.groupId()));
		String state = states.size() == 1 ? OpsSupport.clean(states.iterator().next()) : null;
		return new Place(state, groups.size() == 1 ? groups.iterator().next() : null);
	}

	/* ── The provider of an appointment ─────────────────────────────── */

	/** The one provider with this name, or null: nobody, or more than one. */
	public UUID providerId(UUID org, String name) {
		if (OpsSupport.clean(name) == null) {
			return null;
		}
		List<Provider> fits = named(providers(org), name);
		return fits.size() == 1 ? fits.get(0).id() : null;
	}

	private static List<Provider> named(List<Provider> providers, String name) {
		String person = PayerMatch.person(name);
		List<Provider> fits = providers.stream().filter(p -> p.named(person)).toList();
		List<Provider> working = fits.stream().filter(Provider::working).toList();
		return working.isEmpty() ? fits : working;
	}

	/** The same text the provider pickers use, see ProviderOption. */
	private static String listName(Provider p) {
		com.crm.crm_backend.operations.domain.StaffMember s = new com.crm.crm_backend.operations.domain.StaffMember();
		s.setFirstName(p.first());
		s.setPreferredName(p.preferred());
		s.setLastName(p.last());
		s.setDesignation(p.designation());
		return com.crm.crm_backend.crm.application.CallFlowService.providerName(s);
	}

	/* ── Names to match ─────────────────────────────────────────────── */

	/** The practice's own payers, for the insurance fields. */
	public List<String> payerNames(UUID org) {
		return uses(org, BillingModule.OPERATIONS) ? payers(org).stream().map(PayerRef::name).toList() : List.of();
	}

	@Transactional(readOnly = true)
	public PayerNames names(UserPrincipal who) {
		ops.require(who, OpsSupport.CREDS);
		UUID org = ops.orgId();
		if (!uses(org, BillingModule.CRM)) {
			return new PayerNames(List.of(), List.of()); // no patients and no visits to check
		}
		List<PayerRef> payers = payers(org);
		Map<String, Optional<UUID>> decided = decisions(org);
		record Written(String name, int patients) {
		}
		Map<String, Written> written = new HashMap<>();
		jdbc.query("SELECT insurance_payer, COUNT(*) AS n FROM crm_patients WHERE organization_id = ? AND insurance_payer IS NOT NULL "
				+ "AND coverage_type IS DISTINCT FROM 'SELF_PAY' GROUP BY insurance_payer ORDER BY n DESC, insurance_payer", rs -> {
					String name = rs.getString(1).trim();
					written.merge(PayerMatch.key(name), new Written(name, rs.getInt(2)), (a, b) -> new Written(a.name(), a.patients() + b.patients()));
				}, org);
		List<NameToMatch> open = new ArrayList<>();
		for (Written w : written.values()) {
			if (PayerMatch.noInsurance(w.name()) || PayerMatch.noName(w.name())) {
				continue;
			}
			Match m = PayerMatch.match(w.name(), payers, decided);
			if (m.payer() == null && !m.notOurs()) {
				open.add(new NameToMatch(w.name(), w.patients(), m.suggestion() == null ? null : m.suggestion().id(), m.suggestion() == null ? null : m.suggestion().name()));
			}
		}
		open.sort(Comparator.comparingInt(NameToMatch::patients).reversed().thenComparing(NameToMatch::name, String.CASE_INSENSITIVE_ORDER));
		List<MatchedName> done = jdbc.query("SELECT n.*, p.name AS payer FROM ops_payer_names n LEFT JOIN ops_payers p ON p.id = n.payer_id "
				+ "WHERE n.organization_id = ? ORDER BY LOWER(n.name)",
				(rs, i) -> new MatchedName(rs.getString("name"), rs.getObject("payer_id", UUID.class), rs.getString("payer"),
						written.containsKey(rs.getString("name_key")) ? written.get(rs.getString("name_key")).patients() : 0,
						rs.getString("decided_by"), rs.getTimestamp("decided_at").toInstant()), org);
		return new PayerNames(open, done);
	}

	@Transactional
	public PayerNames decide(UserPrincipal who, NameDecision d) {
		ops.require(who, OpsSupport.CREDS);
		UUID org = ops.orgId();
		String name = OpsSupport.clean(d.name());
		String key = PayerMatch.key(name);
		if (key.isEmpty() || name.length() > 150) {
			throw ApiException.badRequest("Choose an insurance name.");
		}
		if (Boolean.TRUE.equals(d.undo())) {
			jdbc.update("DELETE FROM ops_payer_names WHERE organization_id = ? AND name_key = ?", org, key);
			return names(who);
		}
		if (d.payerId() != null && payers(org).stream().noneMatch(p -> p.id().equals(d.payerId()))) {
			throw ApiException.badRequest("Choose one of your active payers.");
		}
		jdbc.update("INSERT INTO ops_payer_names (organization_id, name_key, name, payer_id, decided_by) VALUES (?, ?, ?, ?, ?) "
				+ "ON CONFLICT (organization_id, name_key) DO UPDATE SET name = EXCLUDED.name, payer_id = EXCLUDED.payer_id, "
				+ "decided_by = EXCLUDED.decided_by, decided_at = NOW()", org, key, name, d.payerId(), ops.actorName(who));
		return names(who);
	}

	/* ── What the practice recorded ─────────────────────────────────── */

	private List<PayerRef> payers(UUID org) {
		return jdbc.query("SELECT id, name, short_name, payer_type FROM ops_payers WHERE organization_id = ? AND active ORDER BY sort_order, name",
				(rs, i) -> new PayerRef(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4)), org);
	}

	private Map<String, Optional<UUID>> decisions(UUID org) {
		Map<String, Optional<UUID>> out = new HashMap<>();
		jdbc.query("SELECT name_key, payer_id FROM ops_payer_names WHERE organization_id = ?", rs -> {
			out.put(rs.getString(1), Optional.ofNullable(rs.getObject(2, UUID.class)));
		}, org);
		return out;
	}

	private List<Provider> providers(UUID org) {
		return jdbc.query("SELECT id, first_name, preferred_name, last_name, designation, status::text FROM staff_members "
				+ "WHERE organization_id = ? AND is_provider ORDER BY last_name, first_name",
				(rs, i) -> new Provider(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)), org);
	}

	private List<Enrollment> enrollments(UUID org) {
		return jdbc.query("SELECT staff_id, payer_id, status, products, state, group_id, effective_on, recred_due, updated_at, owner_user_id, id FROM ops_payer_enrollments WHERE organization_id = ?",
				(rs, i) -> new Enrollment(rs.getObject(11, UUID.class), rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4), OpsSupport.clean(rs.getString(5)),
						rs.getObject(6, UUID.class), day(rs.getDate(7)), day(rs.getDate(8)), day(rs.getDate(9)), rs.getObject(10, UUID.class)), org);
	}

	private List<Office> offices(UUID org) {
		return jdbc.query("SELECT name, group_id, NULLIF(vals->>'state', '') FROM ops_locations WHERE organization_id = ? AND active",
				(rs, i) -> new Office(rs.getString(1), rs.getObject(2, UUID.class), rs.getString(3)), org);
	}

	private Map<UUID, List<Office>> officesOf(UUID org) {
		Map<UUID, List<Office>> out = new HashMap<>();
		jdbc.query("SELECT pl.staff_id, l.name, l.group_id, NULLIF(l.vals->>'state', '') FROM ops_provider_locations pl JOIN ops_locations l ON l.id = pl.location_id "
				+ "WHERE pl.organization_id = ? AND l.active", rs -> {
					out.computeIfAbsent(rs.getObject(1, UUID.class), x -> new ArrayList<>()).add(new Office(rs.getString(2), rs.getObject(3, UUID.class), rs.getString(4)));
				}, org);
		return out;
	}

	private static LocalDate day(Date d) {
		return d == null ? null : d.toLocalDate();
	}
}
