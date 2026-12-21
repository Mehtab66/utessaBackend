package com.crm.crm_backend.crm.application;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.billing.application.EntitlementService;
import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.crm.api.dto.ReferralReportDtos.Line;
import com.crm.crm_backend.crm.api.dto.ReferralReportDtos.LostPatient;
import com.crm.crm_backend.crm.api.dto.ReferralReportDtos.Month;
import com.crm.crm_backend.crm.api.dto.ReferralReportDtos.Outreach;
import com.crm.crm_backend.crm.api.dto.ReferralReportDtos.Report;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.domain.Referral;
import com.crm.crm_backend.crm.domain.ReferralPartner;
import com.crm.crm_backend.crm.domain.ReferralStatus;
import com.crm.crm_backend.crm.infrastructure.ReferralRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Where referrals come from and go to, which patients were lost, and what outreach brought. A report counts the
 * referrals that came in or were made in its dates, and what happened to them until now.
 */
@Service
public class ReferralReports {

	/** Closed with one of these, a referral was never a patient to see. */
	static final Set<String> MISTAKES = Set.of("Duplicate referral", "Created by mistake");

	private static final Set<ReferralStatus> SEEN = EnumSet.of(ReferralStatus.SEEN, ReferralStatus.REPORT_RECEIVED, ReferralStatus.COMPLETED);
	private static final Set<ReferralStatus> BOOKED = EnumSet.of(ReferralStatus.SCHEDULED, ReferralStatus.NO_SHOW, ReferralStatus.SEEN,
			ReferralStatus.REPORT_RECEIVED, ReferralStatus.COMPLETED);
	/** Days before and after the first contact with a provider. */
	private static final int WINDOW = 90;

	private final ReferralRepository repository;
	private final JdbcTemplate jdbc;
	private final CrmSupport support;
	private final EntitlementService entitlements;

	public ReferralReports(ReferralRepository repository, JdbcTemplate jdbc, CrmSupport support, EntitlementService entitlements) {
		this.repository = repository;
		this.jdbc = jdbc;
		this.support = support;
		this.entitlements = entitlements;
	}

	/** First time of each step, recorded as it happened. */
	private record Times(Instant created, Instant sent, Instant answered, Instant booked, boolean seen) {
	}

	/** One referral with what the report needs to know about it. */
	private record Item(Referral r, String office, String officeKey, boolean booked, boolean seen, boolean lost, boolean report, Double replyDays,
			Double scheduleDays) {
	}

	@Transactional(readOnly = true)
	public Report report(UserPrincipal principal, LocalDate from, LocalDate to) {
		support.require(principal, "referrals");
		check(from, to);
		UUID org = support.orgId();
		Map<UUID, Times> times = times(org);
		Set<UUID> withReport = new HashSet<>(jdbc.queryForList(
				"SELECT DISTINCT referral_id FROM crm_referral_documents WHERE organization_id = ? AND kind = 'REPORT'", UUID.class, org));
		Map<UUID, ReferralPartner> partners = support.partners();
		List<Item> all = repository.findByOrganizationIdOrderByReceivedOnDescCreatedAtDesc(org).stream().filter(r -> counts(r, times.get(r.getId())))
				.map(r -> item(r, partners.get(r.getReferralPartnerId()), times.get(r.getId()), withReport.contains(r.getId()))).toList();

		LocalDate before = from.minusDays(ChronoUnit.DAYS.between(from, to) + 1);
		List<Item> now = all.stream().filter(i -> within(i.r().getReceivedOn(), from, to)).toList();
		List<Item> then = all.stream().filter(i -> within(i.r().getReceivedOn(), before, from.minusDays(1))).toList();
		List<Item> in = side(now, false);
		List<Item> out = side(now, true);
		List<Item> inBefore = side(then, false);
		List<Item> outBefore = side(then, true);

		Map<UUID, String> arrived = arrived(org);
		Map<String, List<Line>> sources = new LinkedHashMap<>();
		sources.put("office", lines(in, inBefore, Item::officeKey, Item::office));
		sources.put("doctor", lines(in, inBefore, i -> i.r().getReferringProviderName()));
		sources.put("service", lines(in, inBefore, i -> i.r().getServiceRequested()));
		sources.put("insurance", lines(in, inBefore, i -> i.r().getInsurancePayer()));
		sources.put("how", lines(in, inBefore, i -> arrived.getOrDefault(i.r().getId(), "Entered by your team")));
		Map<String, List<Line>> destinations = new LinkedHashMap<>();
		destinations.put("office", lines(out, outBefore, Item::officeKey, Item::office));
		destinations.put("service", lines(out, outBefore, i -> i.r().getServiceRequested()));
		destinations.put("insurance", lines(out, outBefore, i -> i.r().getInsurancePayer()));
		destinations.put("doctor", lines(out, outBefore, i -> i.r().getReferringProviderName()));

		return new Report(from, to, line("all", "Received", in, inBefore.size()), line("all", "Sent", out, outBefore.size()), sources, destinations,
				months(all, to), lost(now));
	}

	/** Not a duplicate or a mistake, and an outgoing one really left. */
	private static boolean counts(Referral r, Times t) {
		return !mistake(r) && (!r.isOutbound() || r.getStatus() != ReferralStatus.DRAFT && (r.getStatus() != ReferralStatus.CANCELLED || t != null && t.sent() != null));
	}

	private static boolean mistake(Referral r) {
		return r.getClosedReason() != null && MISTAKES.contains(r.getClosedReason());
	}

	private static Item item(Referral r, ReferralPartner partner, Times t, boolean report) {
		String office = partner != null ? partner.getName() : first(r.getOfficeName(), r.isOutbound() ? r.getReferredToProvider() : r.getReferringProviderName());
		String key = partner != null ? partner.getId().toString() : null;
		// A declined referral that went to another office is closed too, but nobody was seen there
		boolean done = r.getDeclineReason() == null || !r.isOutbound();
		boolean seen = done && (SEEN.contains(r.getStatus()) || r.getStatus() == ReferralStatus.CANCELLED && t != null && t.seen());
		boolean booked = seen || done && (BOOKED.contains(r.getStatus()) || r.getAppointmentAt() != null);
		boolean lost = !r.isOpen() && !seen && r.getStatus() != ReferralStatus.COMPLETED;
		Instant start = t == null ? null : r.isOutbound() ? t.sent() : t.created();
		return new Item(r, office, key, booked, seen, lost, report && r.isOutbound(), t == null ? null : days(start, t.answered()),
				t == null ? null : days(start, t.booked()));
	}

	/** Lines written by the upgrade have no real time, and a referral entered later in its life has no real first step. */
	private Map<UUID, Times> times(UUID org) {
		Map<UUID, Times> map = new HashMap<>();
		RowCallbackHandler row = rs -> map.put(rs.getObject("id", UUID.class), new Times(instant(rs.getTimestamp("created_at")), instant(rs.getTimestamp("sent")),
				instant(rs.getTimestamp("answered")), instant(rs.getTimestamp("booked")), rs.getBoolean("seen")));
		jdbc.query("SELECT r.id, r.created_at, MIN(e.created_at) FILTER (WHERE e.to_status IN ('SENT', 'DELIVERED')) AS sent, "
				+ "MIN(e.created_at) FILTER (WHERE e.from_status IS NOT NULL AND (r.direction = 'OUTBOUND' AND e.to_status IN ('ACCEPTED', 'DECLINED', 'SCHEDULED') "
				+ "OR r.direction <> 'OUTBOUND' AND e.to_status IN ('INSURANCE_VERIFICATION', 'DECLINED'))) AS answered, "
				+ "MIN(e.created_at) FILTER (WHERE e.from_status IS NOT NULL AND e.to_status = 'SCHEDULED') AS booked, "
				+ "BOOL_OR(e.to_status = 'SEEN') AS seen FROM crm_referrals r JOIN crm_referral_events e ON e.referral_id = r.id AND e.source IS DISTINCT FROM 'UPGRADE' "
				+ "WHERE r.organization_id = ? GROUP BY r.id, r.created_at, r.direction", row, org);
		return map;
	}

	/** How an incoming referral reached the practice. Not in the map: staff entered it. */
	private Map<UUID, String> arrived(UUID org) {
		Map<UUID, String> map = new HashMap<>();
		RowCallbackHandler fax = rs -> map.put(rs.getObject("id", UUID.class), "WEB_FORM".equals(rs.getString("source")) ? "Web form" : "Fax or scan");
		jdbc.query("SELECT r.id, f.source FROM crm_referrals r JOIN crm_faxes f ON f.id = r.source_fax_id WHERE r.organization_id = ?", fax, org);
		RowCallbackHandler shared = rs -> map.put(rs.getObject("receiver_referral_id", UUID.class), "Utessa");
		jdbc.query("SELECT receiver_referral_id FROM crm_referral_shares WHERE receiver_org_id = ?", shared, org);
		return map;
	}

	private static List<Line> lines(List<Item> now, List<Item> before, Function<Item, String> label) {
		return lines(now, before, i -> null, label);
	}

	/**
	 * Grouped by key, or by the typed words when there is no key. The same name in capital letters is the same line.
	 * Lines with referrals only in the days before stay in, so an office that stopped sending is seen.
	 */
	private static List<Line> lines(List<Item> now, List<Item> before, Function<Item, String> key, Function<Item, String> label) {
		Function<Item, String> group = i -> key.apply(i) != null ? key.apply(i)
				: CrmSupport.clean(label.apply(i)) == null ? "" : "name:" + label.apply(i).trim().toLowerCase();
		Map<String, List<Item>> current = now.stream().collect(Collectors.groupingBy(group, LinkedHashMap::new, Collectors.toList()));
		Map<String, List<Item>> previous = before.stream().collect(Collectors.groupingBy(group, LinkedHashMap::new, Collectors.toList()));
		Set<String> groups = new LinkedHashSet<>(current.keySet());
		groups.addAll(previous.keySet());
		return groups.stream().map(g -> {
			List<Item> items = current.getOrDefault(g, List.of());
			List<Item> old = previous.getOrDefault(g, List.of());
			String name = g.isEmpty() ? "Not entered" : label.apply(items.isEmpty() ? old.get(0) : items.get(0)).trim();
			return line(g, name, items, old.size());
		}).sorted(Comparator.comparingInt(Line::count).thenComparingInt(Line::previous).reversed().thenComparing(Line::label, String.CASE_INSENSITIVE_ORDER)).toList();
	}

	private static Line line(String id, String label, List<Item> items, int previous) {
		return new Line(id, label, items.size(), previous, count(items, Item::booked), count(items, Item::seen), count(items, Item::lost),
				count(items, i -> i.r().getDeclineReason() != null), count(items, Item::report), average(items, Item::replyDays), average(items, Item::scheduleDays));
	}

	private static int count(List<Item> items, Predicate<Item> which) {
		return (int) items.stream().filter(which).count();
	}

	private static Double average(List<Item> items, Function<Item, Double> value) {
		var a = items.stream().map(value).filter(Objects::nonNull).mapToDouble(Double::doubleValue).average();
		return a.isEmpty() ? null : Math.round(a.getAsDouble() * 10) / 10.0;
	}

	/** The 12 months up to the last day of the report. */
	private static List<Month> months(List<Item> all, LocalDate to) {
		List<Month> list = new ArrayList<>();
		for (int back = 11; back >= 0; back--) {
			YearMonth m = YearMonth.from(to).minusMonths(back);
			List<Item> items = all.stream().filter(i -> !i.r().getReceivedOn().isAfter(to) && YearMonth.from(i.r().getReceivedOn()).equals(m)).toList();
			list.add(new Month(m.toString(), side(items, false).size(), side(items, true).size()));
		}
		return list;
	}

	// ── patients without a visit ────────────────────────────────────────

	/** Lost for good, or open but stuck. The open ones come first. */
	private List<LostPatient> lost(List<Item> items) {
		List<Item> without = items.stream().filter(i -> i.lost() || risk(i.r()) != null).toList();
		Map<UUID, Patient> patients = support.patients(without.stream().map(i -> i.r().getPatientId()).toList());
		return without.stream().map(i -> {
			Referral r = i.r();
			Patient p = patients.get(r.getPatientId());
			String reason = i.lost() ? first(r.getClosedReason(), r.getDeclineReason(), "No reason entered") : risk(r);
			return new LostPatient(r.getId(), p == null ? "Unknown patient" : p.getFullName(), r.getDirection(), first(i.office(), "Office not entered"),
					r.getServiceRequested(), reason, r.getStatus(), !i.lost(), i.lost() ? r.getClosedAt() : r.getStatusChangedAt(), ReferralTimes.nextStep(r));
		}).sorted(Comparator.comparing(LostPatient::open).reversed().thenComparing(LostPatient::since, Comparator.nullsLast(Comparator.reverseOrder()))).toList();
	}

	/** Why an open referral may end without a visit, or null. */
	private static String risk(Referral r) {
		if (!r.isOpen()) {
			return null;
		}
		return switch (r.getStatus()) {
			case NO_SHOW -> "Patient missed the visit";
			case UNREACHABLE -> "The office could not reach the patient";
			case DECLINED -> first(r.getDeclineReason(), "Declined by the office");
			case CONTACTING_PATIENT -> r.getCallAttempts() >= 3 ? "Patient does not answer" : null;
			case INSURANCE_VERIFICATION -> "INACTIVE".equals(r.getInsuranceStatus()) ? "Insurance is not active" : null;
			case AUTHORIZATION_PENDING -> "DENIED".equals(r.getAuthorizationStatus()) ? "Authorization denied" : null;
			default -> null;
		};
	}

	// ── outreach ────────────────────────────────────────────────────────

	private record Contact(UUID lead, boolean visit, LocalDate day) {
	}

	private record Provider(UUID id, String name, String organizationName, String ownerName, String npi, UUID partnerId) {
	}

	/** Providers that Marketing contacted in these dates, and the referrals they sent before and after. */
	@Transactional(readOnly = true)
	public List<Outreach> outreach(UserPrincipal principal, LocalDate from, LocalDate to) {
		support.require(principal, "referrals");
		RoleGuard.requireOrgAccess(principal, "leads");
		check(from, to);
		UUID org = support.orgId();
		entitlements.requireModule(org, BillingModule.MARKETING);
		ZoneId zone = ZoneId.systemDefault();
		Map<UUID, List<Contact>> contacts = jdbc.query("SELECT lead_id, kind, created_at FROM mkt_provider_touches WHERE organization_id = ? AND kind <> 'NOTE' "
				+ "AND created_at >= ? AND created_at < ?",
				(rs, i) -> new Contact(rs.getObject("lead_id", UUID.class), "VISIT".equals(rs.getString("kind")),
						rs.getTimestamp("created_at").toInstant().atZone(zone).toLocalDate()),
				org, Timestamp.from(from.atStartOfDay(zone).toInstant()), Timestamp.from(to.plusDays(1).atStartOfDay(zone).toInstant()))
				.stream().collect(Collectors.groupingBy(Contact::lead));
		if (contacts.isEmpty()) {
			return List.of();
		}
		Map<String, Set<UUID>> partnersByNpi = support.partners().values().stream().filter(p -> CrmSupport.clean(p.getNpi()) != null)
				.collect(Collectors.groupingBy(p -> p.getNpi().trim(), Collectors.mapping(ReferralPartner::getId, Collectors.toSet())));
		List<Referral> received = repository.findByOrganizationIdOrderByReceivedOnDescCreatedAtDesc(org).stream().filter(r -> !r.isOutbound() && !mistake(r)).toList();
		return jdbc.query("SELECT id, name, organization_name, owner_name, npi, referral_partner_id FROM mkt_provider_leads WHERE organization_id = ?",
				(rs, i) -> new Provider(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("organization_name"), rs.getString("owner_name"),
						CrmSupport.clean(rs.getString("npi")), rs.getObject("referral_partner_id", UUID.class)), org)
				.stream().filter(p -> contacts.containsKey(p.id())).map(p -> outreach(p, contacts.get(p.id()), partnersByNpi, received))
				.sorted(Comparator.comparingInt((Outreach o) -> o.after() == null ? -1 : o.after()).reversed().thenComparing(Outreach::name, String.CASE_INSENSITIVE_ORDER))
				.toList();
	}

	private static Outreach outreach(Provider p, List<Contact> contacts, Map<String, Set<UUID>> partnersByNpi, List<Referral> received) {
		Set<UUID> partners = new HashSet<>(p.npi() == null ? Set.of() : partnersByNpi.getOrDefault(p.npi(), Set.of()));
		if (p.partnerId() != null) {
			partners.add(p.partnerId());
		}
		LocalDate start = contacts.stream().map(Contact::day).min(Comparator.naturalOrder()).orElseThrow();
		LocalDate last = contacts.stream().map(Contact::day).max(Comparator.naturalOrder()).orElseThrow();
		int visits = (int) contacts.stream().filter(Contact::visit).count();
		int passed = (int) Math.min(WINDOW, ChronoUnit.DAYS.between(start, LocalDate.now()) + 1);
		if (p.npi() == null && partners.isEmpty()) {
			return new Outreach(p.id(), p.name(), p.organizationName(), p.ownerName(), visits, contacts.size() - visits, start, last, null, null, passed, null);
		}
		List<Referral> theirs = received.stream().filter(r -> r.getReferralPartnerId() != null && partners.contains(r.getReferralPartnerId())
				|| p.npi() != null && p.npi().equals(CrmSupport.clean(r.getReferringProviderNpi()))).toList();
		int before = (int) theirs.stream().filter(r -> within(r.getReceivedOn(), start.minusDays(WINDOW), start.minusDays(1))).count();
		List<Referral> after = theirs.stream().filter(r -> within(r.getReceivedOn(), start, start.plusDays(WINDOW - 1))).toList();
		int booked = (int) after.stream().filter(r -> BOOKED.contains(r.getStatus()) || r.getAppointmentAt() != null).count();
		return new Outreach(p.id(), p.name(), p.organizationName(), p.ownerName(), visits, contacts.size() - visits, start, last, before, after.size(), passed, booked);
	}

	// ── small helpers ───────────────────────────────────────────────────

	private static void check(LocalDate from, LocalDate to) {
		if (to.isBefore(from)) {
			throw ApiException.badRequest("The last day can't be before the first day.");
		}
		if (ChronoUnit.DAYS.between(from, to) > 731) {
			throw ApiException.badRequest("A report can cover up to 2 years.");
		}
	}

	private static List<Item> side(List<Item> items, boolean out) {
		return items.stream().filter(i -> i.r().isOutbound() == out).toList();
	}

	private static boolean within(LocalDate day, LocalDate from, LocalDate to) {
		return !day.isBefore(from) && !day.isAfter(to);
	}

	private static Double days(Instant from, Instant to) {
		return from == null || to == null || to.isBefore(from) ? null : Duration.between(from, to).toMinutes() / 1440.0;
	}

	private static Instant instant(Timestamp t) {
		return t == null ? null : t.toInstant();
	}

	private static String first(String... values) {
		for (String v : values) {
			if (CrmSupport.clean(v) != null) {
				return v.trim();
			}
		}
		return null;
	}
}
