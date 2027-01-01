package com.crm.crm_backend.automations.application;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.billing.application.EntitlementService;
import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.organization.application.RolePermissions;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Each practice's switches, people and time zone, and what was already said. */
@Component
public class AutomationStore {

	private static final Logger log = LoggerFactory.getLogger(AutomationStore.class);
	static final ZoneId EASTERN = ZoneId.of("America/New_York");
	/** Daily work that was missed (server off) still goes out until this hour, never at night. */
	private static final int LAST_HOUR = 20;
	private static final int DRAFT_TRIES = 3;
	/** The people in charge. */
	private static final Set<String> MANAGERS = Set.of("OWNER", "ADMIN", "MANAGER");

	public record Practice(UUID id, String name, ZoneId zone, boolean zoneChosen, String phone, String address) {
	}

	/** {@code recipients} is null when the practice never chose people. */
	public record Settings(boolean enabled, List<UUID> recipients, Map<String, String> texts) {
	}

	public record Person(UUID userId, String name, String email, String role) {
		public String firstName() {
			return name == null || name.isBlank() ? "there" : name.trim().split("\\s+")[0];
		}
	}

	private final JdbcTemplate jdbc;
	private final ObjectMapper json;
	private final EntitlementService entitlements;
	private final RolePermissions roles;
	private final TransactionTemplate tx;

	public AutomationStore(JdbcTemplate jdbc, ObjectMapper json, EntitlementService entitlements, RolePermissions roles, PlatformTransactionManager tm) {
		this.jdbc = jdbc;
		this.json = json;
		this.entitlements = entitlements;
		this.roles = roles;
		this.tx = new TransactionTemplate(tm);
	}

	/* ── Settings ───────────────────────────────────────────────────── */

	/** The time zone is the practice's own choice, else the one from Time Clock or Marketing, else US Eastern. */
	private static final String PRACTICE = """
			SELECT o.id, o.name, p.time_zone, p.phone, p.address, COALESCE(p.time_zone, t.timezone, m.timezone) AS zone
			FROM organizations o
			LEFT JOIN automation_practice p ON p.organization_id = o.id
			LEFT JOIN tc_settings t ON t.organization_id = o.id
			LEFT JOIN mkt_settings m ON m.organization_id = o.id
			""";

	private static Practice practice(java.sql.ResultSet rs) throws java.sql.SQLException {
		return new Practice(rs.getObject("id", UUID.class), rs.getString("name"), zone(rs.getString("zone")), rs.getString("time_zone") != null,
				rs.getString("phone"), rs.getString("address"));
	}

	public Practice practice(UUID org) {
		return jdbc.queryForObject(PRACTICE + " WHERE o.id = ?", (rs, i) -> practice(rs), org);
	}

	static ZoneId zone(String name) {
		try {
			return name == null ? EASTERN : ZoneId.of(name);
		} catch (RuntimeException ex) {
			return EASTERN;
		}
	}

	public void savePractice(UUID org, String timeZone, String phone, String address, String by) {
		jdbc.update("""
				INSERT INTO automation_practice (organization_id, time_zone, phone, address, updated_by_name) VALUES (?, ?, ?, ?, ?)
				ON CONFLICT (organization_id) DO UPDATE SET time_zone = EXCLUDED.time_zone, phone = EXCLUDED.phone, address = EXCLUDED.address,
				  updated_by_name = EXCLUDED.updated_by_name, updated_at = NOW()
				""", org, timeZone, phone, address, by);
	}

	public Settings settings(UUID org, Automation a) {
		List<Settings> rows = jdbc.query("SELECT enabled, recipients, texts FROM automation_settings WHERE organization_id = ? AND automation_key = ?",
				(rs, i) -> {
					Boolean on = (Boolean) rs.getObject("enabled");
					return new Settings(on == null ? a.onByDefault() : on, read(rs.getString("recipients"), new TypeReference<List<UUID>>() {
					}), read(rs.getString("texts"), new TypeReference<Map<String, String>>() {
					}));
				}, org, a.key());
		return rows.isEmpty() ? new Settings(a.onByDefault(), null, null) : rows.get(0);
	}

	/** The practice day this automation last ran, and how many messages it sent that day. */
	public LastRun lastRun(UUID org, Automation a) {
		java.time.LocalDate day = jdbc.query("SELECT last_day FROM automation_settings WHERE organization_id = ? AND automation_key = ?",
				(rs, i) -> rs.getObject("last_day", java.time.LocalDate.class), org, a.key()).stream().findFirst().orElse(null);
		if (day == null) {
			return new LastRun(null, 0);
		}
		Integer alerts = jdbc.queryForObject(
				"SELECT COUNT(*) FROM automation_alerts WHERE organization_id = ? AND automation_key = ? AND created_at::date = ?",
				Integer.class, org, a.key(), Date.valueOf(day));
		Integer emails = jdbc.queryForObject(
				"SELECT COUNT(*) FROM automation_emails WHERE organization_id = ? AND automation_key = ? AND created_at::date = ? AND status = 'SENT'",
				Integer.class, org, a.key(), Date.valueOf(day));
		int texts = 0;
		if (a == Automation.VISIT_REMINDERS) {
			Integer sent = jdbc.queryForObject(
					"SELECT COUNT(*) FROM crm_visit_reminders WHERE organization_id = ? AND created_at::date = ? AND status = 'SENT'",
					Integer.class, org, Date.valueOf(day));
			texts = sent == null ? 0 : sent;
		}
		return new LastRun(day, (alerts == null ? 0 : alerts) + (emails == null ? 0 : emails) + texts);
	}

	public record LastRun(java.time.LocalDate day, int messages) {
	}

	public void save(UUID org, Automation a, Settings s, String by) {
		jdbc.update("""
				INSERT INTO automation_settings (organization_id, automation_key, enabled, recipients, texts, updated_by_name)
				VALUES (?, ?, ?, ?::jsonb, ?::jsonb, ?)
				ON CONFLICT (organization_id, automation_key) DO UPDATE SET enabled = EXCLUDED.enabled, recipients = EXCLUDED.recipients,
				  texts = EXCLUDED.texts, updated_by_name = EXCLUDED.updated_by_name, updated_at = NOW()
				""", org, a.key(), s.enabled(), write(s.recipients()), write(s.texts()), by);
	}

	private <T> T read(String value, TypeReference<T> type) {
		try {
			return value == null ? null : json.readValue(value, type);
		} catch (JsonProcessingException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private String write(Object value) {
		try {
			return value == null ? null : json.writeValueAsString(value);
		} catch (JsonProcessingException ex) {
			throw new IllegalStateException(ex);
		}
	}

	/** The plan has the module and the practice turned it on. A free account's referral pages are not enough. */
	public boolean moduleOn(UUID org, Automation a) {
		if (a.module() == null) {
			return Arrays.stream(BillingModule.values()).anyMatch(m -> moduleOn(org, m));
		}
		return moduleOn(org, a.module()) && (a.also() == null || moduleOn(org, a.also()));
	}

	boolean moduleOn(UUID org, BillingModule module) {
		return entitlements.forOrganization(org).allows(module)
				&& Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM organization_services WHERE organization_id = ? AND service = ?)",
						Boolean.class, org, module.key()));
	}

	/* ── Running ────────────────────────────────────────────────────── */

	/**
	 * Runs {@code work} once a day for every practice that has the automation on, from {@code hour} in the practice's
	 * own time. All it saves for one practice is saved together or not at all, so a crash never loses or doubles it.
	 */
	public void daily(Automation a, int hour, boolean weekdaysOnly, Instant now, BiConsumer<Practice, LocalDate> work) {
		daily(a, LocalTime.of(hour, 0), weekdaysOnly, now, work);
	}

	/** As above, from a time like 7:15. */
	public void daily(Automation a, LocalTime from, boolean weekdaysOnly, Instant now, BiConsumer<Practice, LocalDate> work) {
		run(a, from, weekdaysOnly, now, work);
	}

	/** Runs {@code work} for every practice that has the automation on, each time the job runs. */
	public void each(Automation a, Instant now, BiConsumer<Practice, LocalDate> work) {
		run(a, null, false, now, work);
	}

	private void run(Automation a, LocalTime from, boolean weekdaysOnly, Instant now, BiConsumer<Practice, LocalDate> work) {
		record Row(Practice practice, LocalDate lastDay) {
		}
		List<Row> rows = jdbc.query(PRACTICE.replace("SELECT ", "SELECT s.last_day, ")
				+ " LEFT JOIN automation_settings s ON s.organization_id = o.id AND s.automation_key = ? WHERE COALESCE(s.enabled, ?)"
				+ " AND EXISTS (SELECT 1 FROM organization_services v WHERE v.organization_id = o.id AND (?::text IS NULL OR v.service = ?))",
				(rs, i) -> new Row(practice(rs), rs.getObject("last_day", LocalDate.class)), a.key(), a.onByDefault(),
				a.module() == null ? null : a.module().key(), a.module() == null ? null : a.module().key());
		for (Row row : rows) {
			Practice p = row.practice();
			ZonedDateTime local = now.atZone(p.zone());
			LocalDate today = local.toLocalDate();
			boolean weekend = local.getDayOfWeek() == DayOfWeek.SATURDAY || local.getDayOfWeek() == DayOfWeek.SUNDAY;
			if (from != null && (today.equals(row.lastDay()) || local.toLocalTime().isBefore(from) || local.getHour() >= LAST_HOUR || (weekdaysOnly && weekend))) {
				continue;
			}
			TenantContext.set(p.id(), null, null);
			try {
				tx.executeWithoutResult(s -> {
					if ((from == null || claimDay(p.id(), a, today)) && moduleOn(p.id(), a)) {
						work.accept(p, today);
					}
				});
			} catch (RuntimeException ex) {
				JobRun.problem(p.id(), ex);
				log.warn("Automation {} failed for practice {}: {}", a.key(), p.id(), ex.getClass().getSimpleName());
			} finally {
				TenantContext.clear();
			}
		}
	}

	private boolean claimDay(UUID org, Automation a, LocalDate day) {
		return jdbc.update("""
				INSERT INTO automation_settings (organization_id, automation_key, last_day) VALUES (?, ?, ?)
				ON CONFLICT (organization_id, automation_key) DO UPDATE SET last_day = EXCLUDED.last_day
				WHERE automation_settings.last_day IS DISTINCT FROM EXCLUDED.last_day
				""", org, a.key(), Date.valueOf(day)) == 1;
	}

	/** True the first time only. */
	public boolean first(UUID org, String mark) {
		return jdbc.update("INSERT INTO automation_marks (organization_id, mark) VALUES (?, ?) ON CONFLICT DO NOTHING", org, mark) == 1;
	}

	/** True the first time, and again when the last time was {@code days} or more ago. */
	public boolean firstIn(UUID org, String mark, int days) {
		return jdbc.update("""
				INSERT INTO automation_marks (organization_id, mark) VALUES (?, ?)
				ON CONFLICT (organization_id, mark) DO UPDATE SET created_at = NOW()
				WHERE automation_marks.created_at < NOW() - make_interval(days => ?) + INTERVAL '6 hours'
				""", org, mark, days) == 1;
	}

	/** Forgets marks that start with {@code prefix}, except the ones in {@code keep}. */
	public void forget(UUID org, String prefix, Set<String> keep) {
		for (String mark : jdbc.queryForList("SELECT mark FROM automation_marks WHERE organization_id = ? AND starts_with(mark, ?)", String.class, org, prefix)) {
			if (!keep.contains(mark)) {
				jdbc.update("DELETE FROM automation_marks WHERE organization_id = ? AND mark = ?", org, mark);
			}
		}
	}

	/* ── Work that asks the AI ──────────────────────────────────────── */

	/** Sends the emails of one practice, and returns false to be asked again in 10 minutes. */
	interface Draft {
		boolean write(Practice practice, LocalDate day, boolean lastTry);
	}

	/** Remembers that a summary or review is due. Call it inside {@link #daily}. */
	void due(UUID org, Automation a, LocalDate day, Instant now) {
		jdbc.update("""
				INSERT INTO automation_drafts (organization_id, automation_key, day, next_try_at) VALUES (?, ?, ?, ?)
				ON CONFLICT (organization_id, automation_key) DO UPDATE SET day = EXCLUDED.day, tries = 0, next_try_at = EXCLUDED.next_try_at
				""", org, a.key(), Date.valueOf(day), Timestamp.from(now));
	}

	/**
	 * Writes what is due, up to 3 times, outside any transaction because the AI can take minutes. A try is saved before
	 * it starts, so a crash never writes in a loop. {@code work} saves its emails with {@link #finish}.
	 */
	void drafts(Automation a, Instant now, Draft work) {
		record Row(UUID org, LocalDate day) {
		}
		for (Row row : jdbc.query("SELECT organization_id, day FROM automation_drafts WHERE automation_key = ? AND next_try_at <= ? ORDER BY next_try_at",
				(rs, i) -> new Row(rs.getObject("organization_id", UUID.class), rs.getObject("day", LocalDate.class)), a.key(), Timestamp.from(now))) {
			UUID org = row.org();
			TenantContext.set(org, null, null);
			try {
				Integer tries = jdbc.queryForObject("UPDATE automation_drafts SET tries = tries + 1, next_try_at = ? WHERE organization_id = ? AND automation_key = ? RETURNING tries",
						Integer.class, Timestamp.from(now.plusSeconds(600)), org, a.key());
				Practice p = practice(org);
				boolean today = now.atZone(p.zone()).toLocalDate().equals(row.day());
				if (tries > DRAFT_TRIES || !today || !settings(org, a).enabled() || !moduleOn(org, a) || work.write(p, row.day(), tries == DRAFT_TRIES)) {
					finish(org, a, () -> {
					});
				}
			} catch (RuntimeException ex) {
				JobRun.problem(org, ex);
				log.warn("Automation {} failed for practice {}: {}", a.key(), org, ex.getClass().getSimpleName());
			} finally {
				TenantContext.clear();
			}
		}
	}

	/** Saves the emails and forgets the draft together, so an email never goes out twice. */
	void finish(UUID org, Automation a, Runnable save) {
		tx.executeWithoutResult(s -> {
			if (jdbc.update("DELETE FROM automation_drafts WHERE organization_id = ? AND automation_key = ?", org, a.key()) == 1) {
				save.run();
			}
		});
	}

	/* ── People ─────────────────────────────────────────────────────── */

	/** Everyone in the practice who can open the page the automation is about, the owner first. */
	public List<Person> people(UUID org, Automation a) {
		List<Person> out = new ArrayList<>();
		jdbc.query("""
				SELECT u.id, u.full_name, u.email, m.role, m.custom_role_id FROM memberships m JOIN users u ON u.id = m.user_id
				WHERE m.organization_id = ? ORDER BY (m.role = 'OWNER') DESC, u.full_name, u.id
				""", rs -> {
			UUID custom = rs.getObject("custom_role_id", UUID.class);
			String role = rs.getString("role");
			if (roles.effective(org, role, custom).contains(a.permission())) {
				out.add(new Person(rs.getObject("id", UUID.class), rs.getString("full_name"), rs.getString("email"), custom == null ? role : "CUSTOM"));
			}
		}, org);
		return out;
	}

	/** Who hears: the chosen people who are still here and may see it, else the default. The owner when nobody is left. */
	public List<Person> recipients(UUID org, Automation a) {
		if (a == Automation.WEEKLY_REVIEW) {
			return people(org, a).stream().filter(p -> "OWNER".equals(p.role())).toList();
		}
		if (a == Automation.MORNING_SUMMARY) {
			Map<UUID, Boolean> own = new HashMap<>();
			jdbc.query("SELECT user_id, enabled FROM automation_people WHERE organization_id = ? AND automation_key = ?",
					rs -> {
						own.put(rs.getObject("user_id", UUID.class), rs.getBoolean("enabled"));
					}, org, a.key());
			return people(org, a).stream().filter(p -> MANAGERS.contains(p.role()) && own.getOrDefault(p.userId(), "OWNER".equals(p.role()))).toList();
		}
		List<Person> can = people(org, a);
		List<UUID> chosen = settings(org, a).recipients();
		List<Person> out = can.stream().filter(p -> chosen != null ? chosen.contains(p.userId())
				// Almost every role may look at the inventory, so by default only the people in charge hear about it.
				: a != Automation.SUPPLIES || MANAGERS.contains(p.role())).toList();
		return out.isEmpty() ? can.stream().filter(p -> "OWNER".equals(p.role())).toList() : out;
	}

	/** The person's own switch, for managers only. */
	public boolean mayChoose(UUID org, UUID user, Automation a) {
		return people(org, a).stream().anyMatch(p -> p.userId().equals(user) && MANAGERS.contains(p.role()));
	}

	public void choose(UUID org, UUID user, Automation a, boolean on) {
		jdbc.update("""
				INSERT INTO automation_people (organization_id, user_id, automation_key, enabled) VALUES (?, ?, ?, ?)
				ON CONFLICT (organization_id, user_id, automation_key) DO UPDATE SET enabled = EXCLUDED.enabled
				""", org, user, a.key(), on);
	}

	/** The pages this person can open now. */
	Set<String> permissions(UUID org, UUID user) {
		return jdbc.query("SELECT role, custom_role_id FROM memberships WHERE organization_id = ? AND user_id = ?",
				(rs, i) -> roles.effective(org, rs.getString("role"), rs.getObject("custom_role_id", UUID.class)), org, user).stream().findFirst().orElse(Set.of());
	}

	/** A member of the practice, or null when they left. */
	public Person member(UUID org, UUID userId) {
		return jdbc.query("SELECT u.id, u.full_name, u.email, m.role FROM memberships m JOIN users u ON u.id = m.user_id WHERE m.organization_id = ? AND u.id = ?",
				(rs, i) -> new Person(rs.getObject("id", UUID.class), rs.getString("full_name"), rs.getString("email"), rs.getString("role")), org, userId)
				.stream().findFirst().orElse(null);
	}
}
