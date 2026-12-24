package com.crm.crm_backend.automations.application;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.automations.application.AutomationStore.Practice;
import com.crm.crm_backend.crm.application.RingCentralService;
import com.crm.crm_backend.crm.domain.Appointment;
import com.crm.crm_backend.crm.domain.AppointmentStatus;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.domain.PhoneMessage;
import com.crm.crm_backend.crm.infrastructure.AppointmentRepository;
import com.crm.crm_backend.crm.infrastructure.MessageRepository;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;
import com.crm.crm_backend.marketing.application.ConsentService;
import com.crm.crm_backend.marketing.application.Dispatcher;
import com.crm.crm_backend.marketing.application.MktSupport;
import com.crm.crm_backend.marketing.domain.MktSettings;
import com.crm.crm_backend.shared.tenant.TenantContext;

/**
 * Reminds patients 2 days and 2 hours before a visit, when the practice turned it on. Only people who agreed get a
 * message, only inside allowed hours, and each reminder at most once. The text never says why the patient comes.
 */
@Component
public class VisitReminders {

	private static final Logger log = LoggerFactory.getLogger(VisitReminders.class);
	private static final Set<AppointmentStatus> COMING = Set.of(AppointmentStatus.SCHEDULED, AppointmentStatus.CONFIRMED);
	private static final Set<AppointmentStatus> GONE = Set.of(AppointmentStatus.CANCELLED, AppointmentStatus.RESCHEDULED);
	private static final DateTimeFormatter SHORT_DAY = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US);
	private static final DateTimeFormatter LONG_DAY = DateTimeFormatter.ofPattern("EEEE, MMMM d", Locale.US);
	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
	private static final int EVENING = 18;

	enum Kind {
		TWO_DAYS("2D"), TWO_HOURS("2H");

		final String code;

		Kind(String code) {
			this.code = code;
		}
	}

	private final AutomationStore store;
	private final AutomationMessages messages;
	private final AppointmentRepository appointments;
	private final PatientRepository patients;
	private final MessageRepository texts;
	private final RingCentralService ringCentral;
	private final ConsentService consent;
	private final MktSupport marketing;
	private final Dispatcher dispatcher;
	private final JdbcTemplate jdbc;
	private final TransactionTemplate tx;

	public VisitReminders(AutomationStore store, AutomationMessages messages, AppointmentRepository appointments, PatientRepository patients,
			MessageRepository texts, RingCentralService ringCentral, ConsentService consent, MktSupport marketing, Dispatcher dispatcher, JdbcTemplate jdbc,
			PlatformTransactionManager tm) {
		this.store = store;
		this.messages = messages;
		this.appointments = appointments;
		this.patients = patients;
		this.texts = texts;
		this.ringCentral = ringCentral;
		this.consent = consent;
		this.marketing = marketing;
		this.dispatcher = dispatcher;
		this.jdbc = jdbc;
		this.tx = new TransactionTemplate(tm);
	}

	@ScheduledJob(key = "visit-reminders", name = "Visit reminders to patients", group = "Patient Access", every = "900000",
			about = "Reminds patients 2 days and 2 hours before a visit, for practices that turned it on.")
	public void run() {
		run(Instant.now());
	}

	void run(Instant now) {
		for (UUID org : jdbc.queryForList("SELECT organization_id FROM automation_settings WHERE automation_key = ? AND enabled", UUID.class,
				Automation.VISIT_REMINDERS.key())) {
			if (!store.moduleOn(org, Automation.VISIT_REMINDERS)) {
				continue;
			}
			TenantContext.set(org, null, null);
			try {
				remind(org, now);
			} catch (RuntimeException ex) {
				JobRun.problem(org, ex);
				log.warn("Visit reminders failed for practice {}: {}", org, ex.getClass().getSimpleName());
			} finally {
				TenantContext.clear();
			}
		}
	}

	private void remind(UUID org, Instant now) {
		Practice practice = store.practice(org);
		if (practice.phone() == null) {
			return; // every message says which number to call
		}
		Collection<Appointment> visits = firstOfEachDay(org, practice.zone(), now);
		if (visits.isEmpty()) {
			return;
		}
		Map<UUID, Patient> byId = new HashMap<>();
		patients.findAllById(visits.stream().map(Appointment::getPatientId).distinct().toList()).forEach(p -> byId.put(p.getId(), p));
		Set<UUID> samples = new HashSet<>(jdbc.queryForList("SELECT entity_id FROM crm_sample_records WHERE organization_id = ?", UUID.class, org));
		ConsentService.Gate gate = consent.gate(org, byId.keySet());
		MktSettings rules = marketing.settings(org);
		String name = dispatcher.practiceName(org, rules);
		Map<String, String> wording = ReminderTexts.all(store.settings(org, Automation.VISIT_REMINDERS).texts());
		boolean canText = ringCentral.canText(org);
		for (Appointment visit : visits) {
			Patient patient = byId.get(visit.getPatientId());
			if (patient == null || samples.contains(patient.getId()) || samples.contains(visit.getId()) || !org.equals(patient.getOrganizationId())) {
				continue;
			}
			ZoneId there = MktSupport.clean(patient.getState()) == null ? practice.zone() : marketing.zoneFor(patient.getState(), rules);
			Kind kind = due(now, visit.getStartsAt(), practice.zone(), there, rules.getQuietStartHour(), rules.getQuietEndHour());
			if (kind == null) {
				continue;
			}
			try {
				one(org, practice, name, wording, gate, canText, visit, patient, kind, now);
			} catch (RuntimeException ex) {
				JobRun.problem(org, ex);
				log.warn("Reminder for visit {} failed: {}", visit.getId(), ex.getClass().getSimpleName());
			}
		}
	}

	/** One reminder for a day with several visits: about the first one. It stays the first when it is already over. */
	private Collection<Appointment> firstOfEachDay(UUID org, ZoneId zone, Instant now) {
		Instant from = now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant();
		Instant to = now.atZone(zone).toLocalDate().plusDays(3).atStartOfDay(zone).toInstant();
		Map<String, Appointment> first = new LinkedHashMap<>();
		for (Appointment a : appointments.findByOrganizationIdAndStartsAtBetweenOrderByStartsAtAsc(org, from, to)) {
			if (!GONE.contains(a.getStatus())) {
				first.putIfAbsent(a.getPatientId() + "|" + a.getStartsAt().atZone(zone).toLocalDate(), a);
			}
		}
		first.values().removeIf(a -> !COMING.contains(a.getStatus()) || !a.getStartsAt().isAfter(now));
		return first.values();
	}

	/**
	 * The reminder that may go out now, or null.
	 * <ul>
	 * <li>2 days before: on that calendar day, at the time of the visit or the nearest allowed hour. Never on a later day,
	 * so a visit booked for tomorrow gets only the second one.</li>
	 * <li>2 hours before, until 1 hour before. When that is at night: the evening before.</li>
	 * </ul>
	 * {@code zone} is where the visit is, {@code there} where the patient lives; the hours are the patient's.
	 */
	static Kind due(Instant now, Instant start, ZoneId zone, ZoneId there, int open, int close) {
		ZonedDateTime local = now.atZone(there);
		if (local.getHour() < open || local.getHour() >= close || !start.isAfter(now)) {
			return null;
		}
		ZonedDateTime visit = start.atZone(zone);
		ZonedDateTime two = clamp(visit.minusDays(2).withZoneSameInstant(there), open, close);
		if (!now.isBefore(two.toInstant()) && local.toLocalDate().equals(two.toLocalDate())) {
			return Kind.TWO_DAYS;
		}
		ZonedDateTime hours = start.atZone(there).minusHours(2);
		if (hours.getHour() < open) {
			ZonedDateTime evening = hours.minusDays(1).with(LocalTime.of(Math.min(EVENING, close - 1), 0));
			return !now.isBefore(evening.toInstant()) && local.toLocalDate().equals(evening.toLocalDate()) ? Kind.TWO_HOURS : null;
		}
		hours = clamp(hours, open, close);
		return !now.isBefore(hours.toInstant()) && now.isBefore(start.minusSeconds(3600)) ? Kind.TWO_HOURS : null;
	}

	/** The nearest moment of that day inside the allowed hours, with an hour left to send. */
	private static ZonedDateTime clamp(ZonedDateTime t, int open, int close) {
		return t.getHour() < open ? t.with(LocalTime.of(open, 0)) : t.getHour() >= close - 1 ? t.with(LocalTime.of(close - 1, 0)) : t;
	}

	private void one(UUID org, Practice practice, String name, Map<String, String> wording, ConsentService.Gate gate, boolean canText, Appointment visit,
			Patient patient, Kind kind, Instant now) {
		String mobile = gate.contact(patient, "SMS");
		if (patient.isDoNotContact()) {
			note(visit, "No reminder: do not contact");
			return;
		}
		if (gate.suppression("SMS", mobile) != null) {
			note(visit, "No reminder: opted out of texts");
			return;
		}
		String noText = gate.reason(patient, "SMS", "CARE");
		boolean text = noText == null;
		if (!text && gate.reason(patient, "EMAIL", "CARE") != null) {
			boolean agreed = patient.isConsentSms() || patient.isConsentEmail();
			note(visit, agreed ? "No reminder: no mobile number or email" : "No reminder: no consent");
			return;
		}
		if (!text && kind == Kind.TWO_HOURS) {
			return; // email is only for the first one
		}
		if (text && !canText) {
			return; // the Automations page shows it; it still goes out when the line is back in time
		}
		String contact = text ? mobile : gate.contact(patient, "EMAIL");
		// A number that was refused is not tried again until somebody corrects it.
		if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM crm_visit_reminders WHERE appointment_id = ? AND contact = ? AND status = 'FAILED')",
				Boolean.class, visit.getId(), contact))) {
			return;
		}
		ZonedDateTime at = visit.getStartsAt().atZone(practice.zone());
		LocalDate today = now.atZone(practice.zone()).toLocalDate();
		boolean video = "TELEHEALTH".equals(visit.getMode());
		Map<String, String> values = new HashMap<>();
		values.put("practice", name);
		values.put("first name", firstName(patient));
		values.put("date", (text ? SHORT_DAY : LONG_DAY).format(at));
		values.put("day", at.toLocalDate().equals(today) ? "today" : "tomorrow");
		values.put("time", TIME.format(at));
		values.put("practice phone", practice.phone());
		values.put("practice address", video ? null : practice.address());

		UUID id = UUID.randomUUID();
		if (text) {
			// Saved before sending. If Utessa stops in the middle, the text is never sent a second time.
			if (!claim(id, org, visit, kind, "SMS", contact)) {
				return;
			}
			String body = ReminderTexts.fill(wording.get(kind == Kind.TWO_HOURS ? ReminderTexts.TWO_HOURS : video ? ReminderTexts.VIDEO : ReminderTexts.TWO_DAYS), values);
			String result = sendText(org, patient, contact, body);
			jdbc.update("UPDATE crm_visit_reminders SET status = ? WHERE id = ?", result, id);
			note(visit, switch (result) {
				case "SENT" -> "Reminder text sent";
				case "FAILED" -> "Reminder text failed: check the mobile number";
				default -> "Reminder text not confirmed by RingCentral";
			});
			if ("SENT".equals(result)) {
				JobRun.ok(1);
			}
		} else {
			tx.executeWithoutResult(s -> {
				if (claim(id, org, visit, kind, "EMAIL", contact)) {
					messages.emailPatient(org, Automation.VISIT_REMINDERS, id, contact, name, ReminderTexts.fill(wording.get(ReminderTexts.SUBJECT), values),
							ReminderTexts.fill(wording.get(ReminderTexts.EMAIL), values));
					JobRun.ok(1);
				}
			});
		}
	}

	private boolean claim(UUID id, UUID org, Appointment visit, Kind kind, String channel, String contact) {
		return jdbc.update("INSERT INTO crm_visit_reminders (id, organization_id, appointment_id, kind, starts_at, channel, contact) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
				id, org, visit.getId(), kind.code, Timestamp.from(visit.getStartsAt()), channel, contact) == 1;
	}

	/** SENT, FAILED (refused), or UNKNOWN when RingCentral gave no clear answer. */
	private String sendText(UUID org, Patient patient, String normalized, String body) {
		PhoneMessage m = new PhoneMessage();
		m.setOrganizationId(org);
		m.setPatientId(patient.getId());
		m.setPhone(patient.getPhone());
		m.setPhoneNormalized(normalized);
		m.setContactName(patient.getFullName());
		m.setDirection("OUT");
		m.setBody(body);
		m.setSentByName("Visit reminder");
		m = texts.save(m);
		try {
			ringCentral.deliver(m, null);
		} catch (RuntimeException ex) {
			log.warn("Reminder text not confirmed: {}", ex.getClass().getSimpleName());
			return "UNKNOWN";
		}
		return switch (m.getStatus()) {
			case "SENT", "DELIVERED" -> "SENT";
			case "FAILED" -> "FAILED";
			default -> "UNKNOWN";
		};
	}

	private void note(Appointment visit, String text) {
		jdbc.update("UPDATE crm_appointments SET reminder_note = ? WHERE id = ? AND starts_at = ? AND reminder_note IS DISTINCT FROM ?",
				text, visit.getId(), Timestamp.from(visit.getStartsAt()), text);
	}

	private static String firstName(Patient p) {
		for (String s : new String[] { p.getPreferredName(), p.getFirstName(), p.getFullName() }) {
			if (MktSupport.clean(s) != null) {
				return s.trim().split("\\s+")[0];
			}
		}
		return "there";
	}
}
