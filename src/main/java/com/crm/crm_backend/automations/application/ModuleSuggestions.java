package com.crm.crm_backend.automations.application;

import java.sql.Timestamp;
import java.text.NumberFormat;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.MonthDay;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Currency;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

import com.crm.crm_backend.automations.application.AutomationStore.Practice;
import com.crm.crm_backend.automations.application.SuggestionTexts.Text;
import com.crm.crm_backend.billing.application.EntitlementService;
import com.crm.crm_backend.billing.application.EntitlementService.Entitlements;
import com.crm.crm_backend.billing.application.EntitlementService.State;
import com.crm.crm_backend.billing.application.PricingCatalog;
import com.crm.crm_backend.billing.application.StripeProperties;
import com.crm.crm_backend.billing.domain.BillingInterval;
import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;
import com.crm.crm_backend.organization.application.PracticeAddresses;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.MimeMessage;

/**
 * Tells practice owners about modules they do not have: one module in one email, 14 days apart. It is advertising, so
 * every email carries Utessa's mailing address and an unsubscribe link, and nothing goes out without an address. Only
 * account information is used, never anything about patients.
 */
@Component
public class ModuleSuggestions {

	private static final Logger log = LoggerFactory.getLogger(ModuleSuggestions.class);
	private static final Duration GAP = Duration.ofDays(14);
	/** After every module had its email, and for a module they removed. */
	private static final Duration LONG_GAP = Duration.ofDays(90);
	private static final int FROM_HOUR = 10;
	private static final int TO_HOUR = 17;
	private static final int MAX_TRIES = 3;
	private static final Set<DayOfWeek> DAYS = EnumSet.of(DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY);
	private static final Set<MonthDay> HOLIDAYS = Set.of(MonthDay.of(1, 1), MonthDay.of(6, 19), MonthDay.of(7, 4), MonthDay.of(11, 11), MonthDay.of(12, 25));

	public record Setup(String mailingAddress, boolean paused) {
	}

	public record Unsubscribe(String email, boolean on) {
	}

	private record Owner(String name, String email) {
		String firstName() {
			return name == null || name.isBlank() ? "there" : name.trim().split("\\s+")[0];
		}
	}

	/** What a practice has, and why it can hear from us now. {@code since} is when it last bought something. */
	private record Plan(List<String> have, String firstBought, List<String> missing, BillingInterval interval, Instant since) {
	}

	private final JdbcTemplate jdbc;
	private final AutomationStore store;
	private final EntitlementService entitlements;
	private final PricingCatalog catalog;
	private final StripeProperties stripe;
	private final PracticeAddresses addresses;
	private final ObjectMapper json;
	private final JavaMailSender mail;
	private final String mainUrl;
	private final String apiUrl;

	@Value("${app.mail.from:info@utessa.com}")
	private String mailFrom;

	public ModuleSuggestions(JdbcTemplate jdbc, AutomationStore store, EntitlementService entitlements, PricingCatalog catalog, StripeProperties stripe,
			PracticeAddresses addresses, ObjectMapper json, @Autowired(required = false) JavaMailSender mail,
			@Value("${app.frontend-url:${billing.frontend-url:http://localhost:5173}}") String mainUrl,
			@Value("${marketing.public-api-url:http://localhost:8080}") String apiUrl) {
		this.jdbc = jdbc;
		this.store = store;
		this.entitlements = entitlements;
		this.catalog = catalog;
		this.stripe = stripe;
		this.addresses = addresses;
		this.json = json;
		this.mail = mail;
		this.mainUrl = mainUrl.trim().replaceAll("/+$", "");
		this.apiUrl = apiUrl.trim().replaceAll("/+$", "");
	}

	/* ── The job ────────────────────────────────────────────────────── */

	@ScheduledJob(key = "module-suggestions", name = "Module suggestions", group = "All practices", every = "600000",
			about = "Tuesday to Thursday from 10:00 in each practice's time: one email to the owner about one module they do not have.")
	public void run() {
		run(Instant.now());
	}

	void run(Instant now) {
		// The practice that waited longest goes first, so two practices of one owner take turns.
		run(jdbc.queryForList("""
				SELECT o.id FROM organizations o LEFT JOIN module_suggestions s ON s.organization_id = o.id
				GROUP BY o.id, o.created_at ORDER BY MAX(s.created_at) NULLS FIRST, o.created_at, o.id
				""", UUID.class), now);
	}

	void run(List<UUID> practices, Instant now) {
		Setup setup = setup();
		if (setup.paused() || setup.mailingAddress() == null || mail == null) {
			return;
		}
		Set<String> paused = Set.copyOf(jdbc.queryForList("SELECT kind FROM module_suggestion_texts WHERE paused", String.class));
		for (UUID org : practices) {
			try {
				Practice practice = store.practice(org);
				if (allowedTime(now.atZone(practice.zone()))) {
					handle(practice, setup, paused, now);
				}
			} catch (RuntimeException ex) {
				JobRun.problem(org, ex);
				log.warn("Module suggestion failed for practice {}: {}", org, ex.getClass().getSimpleName());
			}
		}
	}

	static boolean allowedTime(ZonedDateTime local) {
		LocalDate day = local.toLocalDate();
		boolean thanksgiving = day.getMonthValue() == 11 && day.equals(day.with(TemporalAdjusters.dayOfWeekInMonth(4, DayOfWeek.THURSDAY)));
		return DAYS.contains(day.getDayOfWeek()) && local.getHour() >= FROM_HOUR && local.getHour() < TO_HOUR
				&& !HOLIDAYS.contains(MonthDay.from(day)) && !thanksgiving;
	}

	private void handle(Practice practice, Setup setup, Set<String> paused, Instant now) {
		UUID org = practice.id();
		List<Map<String, Object>> waiting = jdbc.queryForList(
				"SELECT id, kind, token, attempts FROM module_suggestions WHERE organization_id = ? AND status = 'QUEUED' AND next_try_at <= ?", org, Timestamp.from(now));
		boolean open = Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM module_suggestions WHERE organization_id = ? AND status = 'QUEUED')", Boolean.class, org));
		if (open && waiting.isEmpty()) {
			return;
		}
		Owner owner = jdbc.query("""
				SELECT u.full_name, u.email FROM memberships m JOIN users u ON u.id = m.user_id
				WHERE m.organization_id = ? AND m.role = 'OWNER' AND u.email_verified ORDER BY m.created_at, m.id LIMIT 1
				""", (rs, i) -> new Owner(rs.getString(1), rs.getString(2).toLowerCase(Locale.ROOT)), org).stream().findFirst().orElse(null);
		boolean stopped = owner == null || !on(owner.email());
		Entitlements e = entitlements.forOrganization(org);
		Plan plan = stopped ? null : plan(org, e, now);
		if (open) {
			Map<String, Object> w = waiting.get(0);
			UUID id = (UUID) w.get("id");
			String kind = (String) w.get("kind");
			// Bought, unsubscribed or paused since the first try: forget it.
			if (stopped || paused.contains(kind) || !stillFits(kind, plan, e)) {
				jdbc.update("UPDATE module_suggestions SET status = 'DROPPED' WHERE id = ?", id);
			} else {
				send(id, kind, (String) w.get("token"), (Integer) w.get("attempts"), practice, owner, plan, e, setup, now);
			}
			return;
		}
		if (stopped) {
			return;
		}
		String kind = e.state() == State.FREE ? trialKind(org, e, paused, now) : plan == null ? null : pick(org, plan, paused, now);
		if (kind == null || sentSince(owner.email(), now.minus(GAP))) {
			return;
		}
		UUID id = UUID.randomUUID();
		String token = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
		jdbc.update("INSERT INTO module_suggestions (id, organization_id, kind, email, token, created_at, next_try_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
				id, org, kind, owner.email(), token.substring(0, 64), Timestamp.from(now), Timestamp.from(now));
		send(id, kind, token.substring(0, 64), 0, practice, owner, plan, e, setup, now);
	}

	private boolean stillFits(String kind, Plan plan, Entitlements e) {
		return switch (kind) {
			case SuggestionTexts.TRIAL -> e.state() == State.FREE && e.trialDaysAvailable() > 0;
			case SuggestionTexts.OVERVIEW -> plan != null && plan.missing().size() > 1;
			default -> plan != null && plan.missing().contains(kind);
		};
	}

	/** Failed emails count too: the address may still have got it. */
	private boolean sentSince(String email, Instant from) {
		return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM module_suggestions WHERE email = ? AND status <> 'DROPPED' AND created_at > ?)",
				Boolean.class, email, Timestamp.from(from.plus(slack()))));
	}

	/** The job starts a few minutes earlier or later each day, and that must not cost a whole day. */
	private static Duration slack() {
		return Duration.ofHours(8);
	}

	/* ── What to suggest ────────────────────────────────────────────── */

	/** Null when the practice should hear nothing: trial, unpaid, ending, or a change less than 14 days ago. */
	private Plan plan(UUID org, Entitlements e, Instant now) {
		if (e.state() != State.ACTIVE || e.cancellationScheduled() || e.paymentOverdue()) {
			return null;
		}
		Map<String, Instant> live = new TreeMap<>(Comparator.comparingInt(ModuleSuggestions::position));
		Map<String, Instant> firstBought = new HashMap<>();
		Map<String, Instant> removed = new HashMap<>();
		BillingInterval[] interval = { BillingInterval.MONTHLY };
		Instant[] paidSince = { null };
		jdbc.query("""
				SELECT i.module_key, i.status::text AS status, i.created_at, i.updated_at, s.billing_interval::text AS billing_interval, s.paid_billing_started_at
				FROM organization_subscriptions s JOIN subscription_items i ON i.subscription_id = s.id
				WHERE s.organization_id = ? AND i.module_key <> 'seat'
				""", rs -> {
			String key = rs.getString("module_key");
			Instant created = rs.getTimestamp("created_at").toInstant();
			if ("YEARLY".equals(rs.getString("billing_interval"))) {
				interval[0] = BillingInterval.YEARLY;
			}
			Timestamp paid = rs.getTimestamp("paid_billing_started_at");
			paidSince[0] = paid == null ? null : paid.toInstant();
			firstBought.merge(key, created, (a, b) -> a.isBefore(b) ? a : b);
			if ("REMOVED".equals(rs.getString("status"))) {
				removed.merge(key, rs.getTimestamp("updated_at").toInstant(), (a, b) -> a.isAfter(b) ? a : b);
			} else {
				live.merge(key, created, (a, b) -> a.isAfter(b) ? a : b);
			}
		}, org);
		if (live.isEmpty() || paidSince[0] == null) {
			return null;
		}
		Instant since = paidSince[0];
		for (Map.Entry<String, Instant> l : live.entrySet()) {
			// The same module on a new line (another price or billing cycle) is not a new module.
			Instant gone = removed.get(l.getKey());
			boolean replaced = gone != null && Duration.between(gone, l.getValue()).abs().compareTo(Duration.ofDays(1)) < 0;
			if (!replaced && l.getValue().isAfter(since)) {
				since = l.getValue();
			}
		}
		if (since.plus(GAP).isAfter(now)) {
			return null;
		}
		String first = live.keySet().stream().min(Comparator.comparing((String k) -> firstBought.get(k)).thenComparing(ModuleSuggestions::position)).orElseThrow();
		List<String> missing = SuggestionTexts.order(first).stream().filter(k -> !live.containsKey(k))
				.filter(k -> removed.get(k) == null || removed.get(k).plus(LONG_GAP).isBefore(now)).filter(this::forSale).toList();
		return new Plan(List.copyOf(live.keySet()), first, missing, interval[0], since);
	}

	private static int position(String moduleKey) {
		return BillingModule.fromKey(moduleKey).map(Enum::ordinal).orElse(99);
	}

	private boolean forSale(String key) {
		BillingModule m = BillingModule.fromKey(key).orElseThrow();
		try {
			return catalog.sellsModule(m);
		} catch (RuntimeException priceListDown) {
			var p = stripe.prices().forModule(m);
			return p != null && filled(p.forInterval(BillingInterval.MONTHLY)) && filled(p.forInterval(BillingInterval.YEARLY));
		}
	}

	private static boolean filled(String s) {
		return s != null && !s.isBlank();
	}

	/** Each missing module once, then one overview, then the longest-ago one every 90 days. */
	private String pick(UUID org, Plan plan, Set<String> paused, Instant now) {
		Map<String, Instant> last = new HashMap<>();
		jdbc.query("SELECT kind, MAX(created_at) AS at FROM module_suggestions WHERE organization_id = ? AND status <> 'DROPPED' GROUP BY kind", rs -> {
			last.put(rs.getString("kind"), rs.getTimestamp("at").toInstant());
		}, org);
		Map<String, Instant> looked = new HashMap<>();
		jdbc.query("SELECT module_key, seen_at FROM module_interest WHERE organization_id = ?", rs -> {
			looked.put(rs.getString("module_key"), rs.getTimestamp("seen_at").toInstant());
		}, org);
		// A module somebody looked at after its last email moves to the front.
		List<String> open = new ArrayList<>(plan.missing().stream().filter(k -> !paused.contains(k)).toList());
		open.sort(Comparator.comparing((String k) -> looked.containsKey(k) && (last.get(k) == null || looked.get(k).isAfter(last.get(k))) ? 0 : 1));
		Instant newest = last.values().stream().max(Comparator.naturalOrder()).orElse(Instant.EPOCH);
		boolean afterGap = !newest.plus(GAP).minus(slack()).isAfter(now);
		boolean afterLongGap = !newest.plus(LONG_GAP).minus(slack()).isAfter(now);
		String fresh = open.stream().filter(k -> !last.containsKey(k)).findFirst().orElse(null);
		if (fresh != null) {
			return afterGap ? fresh : null;
		}
		if (plan.missing().size() > 1 && !last.containsKey(SuggestionTexts.OVERVIEW) && !paused.contains(SuggestionTexts.OVERVIEW)) {
			return afterGap ? SuggestionTexts.OVERVIEW : null;
		}
		if (!afterLongGap || open.isEmpty()) {
			return null;
		}
		String front = open.get(0);
		return looked.containsKey(front) && looked.get(front).isAfter(last.get(front)) ? front : open.stream().min(Comparator.comparing(last::get)).orElseThrow();
	}

	/** Once, 14 days after a free account signed up, if it never had a trial or a paid plan. */
	private String trialKind(UUID org, Entitlements e, Set<String> paused, Instant now) {
		boolean send = e.trialDaysAvailable() > 0 && !paused.contains(SuggestionTexts.TRIAL) && Boolean.TRUE.equals(jdbc.queryForObject("""
				SELECT o.created_at <= ? AND NOT EXISTS (SELECT 1 FROM module_suggestions s WHERE s.organization_id = o.id AND s.kind = 'trial' AND s.status <> 'DROPPED')
				FROM organizations o WHERE o.id = ?
				""", Boolean.class, Timestamp.from(now.minus(GAP)), org));
		return send ? SuggestionTexts.TRIAL : null;
	}

	/* ── Sending ────────────────────────────────────────────────────── */

	private void send(UUID id, String kind, String token, int triesBefore, Practice practice, Owner owner, Plan plan, Entitlements e, Setup setup, Instant now) {
		int tries = triesBefore + 1;
		// Saved before the try: a crash can cost one try, but never sends in a loop.
		jdbc.update("UPDATE module_suggestions SET attempts = ?, next_try_at = ? WHERE id = ?", tries,
				Timestamp.from(now.plus(Duration.ofMinutes(tries == 1 ? 20 : 40))), id);
		try {
			if (tries > MAX_TRIES) {
				jdbc.update("UPDATE module_suggestions SET status = 'FAILED' WHERE id = ?", id);
				return;
			}
			Text text = text(kind);
			Map<String, String> v = values(kind, text, practice, owner, plan, e);
			String link = addresses.of(practice.id()) + (SuggestionTexts.TRIAL.equals(kind) ? "/app/crm/appointments?" : "/app/modules?plans=" + (SuggestionTexts.OVERVIEW.equals(kind) ? "all" : kind) + "&")
					+ "suggestion=" + token;
			deliver(owner.email(), SuggestionTexts.fill(text.subject(), v), SuggestionTexts.fill(text.body(), v) + OperationsReminders.SIGNATURE, SuggestionTexts.button(kind), link,
					token, setup.mailingAddress());
			jdbc.update("UPDATE module_suggestions SET status = 'SENT', sent_at = ? WHERE id = ?", Timestamp.from(now), id);
			JobRun.ok(1);
		} catch (Exception ex) {
			log.warn("Module suggestion {} was not sent (try {}): {}", id, tries, ex.getClass().getSimpleName());
			if (returned(ex)) {
				stop(owner.email(), "RETURNED");
				jdbc.update("UPDATE module_suggestions SET status = 'FAILED' WHERE id = ?", id);
				return;
			}
			JobRun.problem(practice.id(), ex);
			if (tries >= MAX_TRIES) {
				jdbc.update("UPDATE module_suggestions SET status = 'FAILED' WHERE id = ?", id);
			}
		}
	}

	private Map<String, String> values(String kind, Text text, Practice practice, Owner owner, Plan plan, Entitlements e) {
		Map<String, String> v = new HashMap<>();
		v.put("first name", owner.firstName());
		v.put("practice", practice.name());
		v.put("days", String.valueOf(e.trialDaysAvailable() > 0 ? e.trialDaysAvailable() : stripe.trialDays()));
		if (plan != null) {
			v.put("their modules", list(plan.have().stream().map(ModuleSuggestions::label).toList()));
			v.put("it or them", plan.have().size() == 1 ? "it" : "them");
			v.put("other modules", plan.missing().stream().map(k -> SuggestionTexts.summary(BillingModule.fromKey(k).orElseThrow())).collect(Collectors.joining("\n")));
			BillingModule.fromKey(kind).ifPresent(m -> {
				v.put("line", text.firstLines().get(plan.firstBought()));
				v.put("price", price(m, plan.interval()));
			});
		}
		return v;
	}

	private static String label(String key) {
		return BillingModule.fromKey(key).map(BillingModule::label).orElse(key);
	}

	private static String list(List<String> names) {
		return names.size() == 1 ? names.get(0) : String.join(", ", names.subList(0, names.size() - 1)) + " and " + names.get(names.size() - 1);
	}

	/** Like "$49 a month"; null when the price can't be read. */
	private String price(BillingModule m, BillingInterval interval) {
		try {
			PricingCatalog.PriceInfo p = catalog.modulePrice(m, interval);
			NumberFormat f = NumberFormat.getCurrencyInstance(Locale.US);
			f.setCurrency(Currency.getInstance(p.currency().toUpperCase(Locale.ROOT)));
			if (p.unitAmount() % 100 == 0) {
				f.setMaximumFractionDigits(0);
			}
			return f.format(p.unitAmount() / 100.0) + (interval == BillingInterval.YEARLY ? " a year" : " a month");
		} catch (RuntimeException ex) {
			return null;
		}
	}

	private void deliver(String to, String subject, String body, String button, String link, String token, String address) throws Exception {
		String stop = mainUrl + "/s/" + token;
		MimeMessage message = mail.createMimeMessage();
		MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
		helper.setFrom(mailFrom, "Utessa");
		helper.setTo(to);
		helper.setSubject(subject);
		message.addHeader("List-Unsubscribe", "<" + apiUrl + "/api/v1/public/suggestions/" + token + "/unsubscribe>");
		message.addHeader("List-Unsubscribe-Post", "List-Unsubscribe=One-Click");
		String why = "You get this because you own a Utessa account.";
		helper.setText(body + "\n\n" + button + ": " + link + "\n\n" + why + "\nUnsubscribe from suggestions: " + stop + "\n" + address,
				AutomationMessages.html(body, button, link, """
						<p style="margin: 28px 0 0; padding-top: 14px; border-top: 1px solid #e5e7eb; color: #64748b; font-size: 12px; line-height: 1.5;">%s
						<a href="%s" style="color: #64748b;">Unsubscribe from suggestions</a><br>%s</p>
						""".formatted(why, HtmlUtils.htmlEscape(stop), HtmlUtils.htmlEscape(address))));
		mail.send(message);
	}

	/** The mail server said this address does not exist. */
	private static boolean returned(Throwable ex) {
		for (Throwable t = ex; t != null; t = t.getCause()) {
			if (t instanceof SendFailedException s && s.getInvalidAddresses() != null && s.getInvalidAddresses().length > 0) {
				return true;
			}
			if (t instanceof MailSendException m) {
				for (Exception inner : m.getMessageExceptions()) {
					if (inner instanceof MessagingException && inner != ex && returned(inner)) {
						return true;
					}
				}
			}
		}
		return false;
	}

	/* ── People ─────────────────────────────────────────────────────── */

	public boolean on(String email) {
		return !Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM module_suggestion_stops WHERE email = ?)", Boolean.class, email.toLowerCase(Locale.ROOT)));
	}

	private void stop(String email, String reason) {
		jdbc.update("INSERT INTO module_suggestion_stops (email, reason) VALUES (?, ?) ON CONFLICT DO NOTHING", email.toLowerCase(Locale.ROOT), reason);
	}

	public void set(String email, boolean on) {
		if (on) {
			jdbc.update("DELETE FROM module_suggestion_stops WHERE email = ?", email.toLowerCase(Locale.ROOT));
		} else {
			stop(email, "UNSUBSCRIBED");
		}
	}

	/** Null when the link is not one of ours. */
	public Unsubscribe byToken(String token) {
		return jdbc.queryForList("SELECT email FROM module_suggestions WHERE token = ?", String.class, token).stream().findFirst()
				.map(email -> new Unsubscribe(email, on(email))).orElse(null);
	}

	public void clicked(UUID org, String token) {
		jdbc.update("UPDATE module_suggestions SET clicked_at = NOW() WHERE token = ? AND organization_id = ? AND clicked_at IS NULL", token, org);
	}

	/** Somebody looked at a module the practice does not have. */
	public void looked(UUID org, BillingModule module) {
		if (!entitlements.forOrganization(org).allows(module)) {
			jdbc.update("INSERT INTO module_interest (organization_id, module_key) VALUES (?, ?) ON CONFLICT (organization_id, module_key) DO UPDATE SET seen_at = NOW()",
					org, module.key());
		}
	}

	/* ── Platform admins ────────────────────────────────────────────── */

	public Setup setup() {
		return jdbc.query("SELECT mailing_address, paused FROM module_suggestion_settings", (rs, i) -> new Setup(rs.getString(1), rs.getBoolean(2)))
				.stream().findFirst().orElse(new Setup(null, false));
	}

	public void save(Setup s, String by) {
		jdbc.update("""
				INSERT INTO module_suggestion_settings (id, mailing_address, paused, updated_by_name) VALUES (1, ?, ?, ?)
				ON CONFLICT (id) DO UPDATE SET mailing_address = EXCLUDED.mailing_address, paused = EXCLUDED.paused,
				  updated_by_name = EXCLUDED.updated_by_name, updated_at = NOW()
				""", s.mailingAddress(), s.paused(), by);
	}

	public Text text(String kind) {
		Text standard = SuggestionTexts.standard(kind);
		return jdbc.query("SELECT subject, body, first_lines FROM module_suggestion_texts WHERE kind = ? AND subject IS NOT NULL",
				(rs, i) -> new Text(rs.getString(1), rs.getString(2), lines(rs.getString(3))), kind).stream().findFirst().orElse(standard);
	}

	public boolean paused(String kind) {
		return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM module_suggestion_texts WHERE kind = ? AND paused)", Boolean.class, kind));
	}

	/** The standard wording is not saved, so later changes to it still arrive. */
	public void save(String kind, Text text, boolean paused, String by) {
		Text t = SuggestionTexts.check(kind, text);
		boolean standard = t.equals(SuggestionTexts.standard(kind));
		jdbc.update("""
				INSERT INTO module_suggestion_texts (kind, subject, body, first_lines, paused, updated_by_name) VALUES (?, ?, ?, ?::jsonb, ?, ?)
				ON CONFLICT (kind) DO UPDATE SET subject = EXCLUDED.subject, body = EXCLUDED.body, first_lines = EXCLUDED.first_lines, paused = EXCLUDED.paused,
				  updated_by_name = EXCLUDED.updated_by_name, updated_at = NOW()
				""", kind, standard ? null : t.subject(), standard ? null : t.body(), standard || t.firstLines() == null ? null : write(t.firstLines()), paused, by);
	}

	/** kind → sent, clicked, bought within 30 days. */
	public Map<String, int[]> results() {
		Map<String, int[]> out = new HashMap<>();
		jdbc.query("""
				SELECT s.kind, COUNT(*), COUNT(s.clicked_at), COUNT(*) FILTER (WHERE CASE WHEN s.kind = 'trial'
				    THEN o.trial_ends_at > o.trial_starts_at AND o.trial_starts_at BETWEEN s.sent_at AND s.sent_at + INTERVAL '30 days'
				    ELSE EXISTS (SELECT 1 FROM organization_subscriptions b JOIN subscription_items i ON i.subscription_id = b.id
				      WHERE b.organization_id = s.organization_id AND i.status::text IN ('ACTIVE', 'SCHEDULED_REMOVAL', 'REMOVED') AND i.module_key <> 'seat'
				        AND (s.kind = 'overview' OR i.module_key = s.kind) AND i.created_at BETWEEN s.sent_at AND s.sent_at + INTERVAL '30 days'
				        AND NOT EXISTS (SELECT 1 FROM subscription_items old WHERE old.subscription_id = b.id AND old.module_key = i.module_key AND old.created_at < s.sent_at)) END)
				FROM module_suggestions s JOIN organizations o ON o.id = s.organization_id WHERE s.status = 'SENT' GROUP BY s.kind
				""", rs -> {
			out.put(rs.getString(1), new int[] { rs.getInt(2), rs.getInt(3), rs.getInt(4) });
		});
		return out;
	}

	public int stops() {
		return jdbc.queryForObject("SELECT COUNT(*) FROM module_suggestion_stops", Integer.class);
	}

	private Map<String, String> lines(String value) {
		try {
			return value == null ? null : json.readValue(value, new TypeReference<LinkedHashMap<String, String>>() {
			});
		} catch (JsonProcessingException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private String write(Object value) {
		try {
			return json.writeValueAsString(value);
		} catch (JsonProcessingException ex) {
			throw new IllegalStateException(ex);
		}
	}
}
