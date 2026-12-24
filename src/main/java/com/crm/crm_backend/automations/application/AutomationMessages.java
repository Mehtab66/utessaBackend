package com.crm.crm_backend.automations.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

import com.crm.crm_backend.automations.application.AutomationStore.Person;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;
import com.crm.crm_backend.organization.application.PracticeAddresses;

import jakarta.mail.internet.MimeMessage;

/** Alerts under the bell and emails of the automations. Emails wait in a queue and get 3 tries within an hour. */
@Component
public class AutomationMessages {

	private static final Logger log = LoggerFactory.getLogger(AutomationMessages.class);
	private static final int MAX_TRIES = 3;

	public record Alert(UUID id, String title, String body, String link, boolean urgent, Instant createdAt) {
	}

	private record Email(UUID id, UUID org, String automation, UUID reminderId, String to, String fromName, String subject, String body, String button,
			String link, int attempts) {
	}

	private final JdbcTemplate jdbc;
	private final PracticeAddresses addresses;
	private final AutomationStore store;
	private final JavaMailSender mail;

	@Value("${app.mail.from:info@utessa.com}")
	private String mailFrom;

	public AutomationMessages(JdbcTemplate jdbc, PracticeAddresses addresses, AutomationStore store, @Autowired(required = false) JavaMailSender mail) {
		this.jdbc = jdbc;
		this.addresses = addresses;
		this.store = store;
		this.mail = mail;
	}

	/* ── Under the bell ─────────────────────────────────────────────── */

	/** With {@code replace}, the person's older unread message of the same automation goes away. */
	public void alert(UUID org, Automation a, UUID user, String title, String body, String link, boolean urgent, boolean replace) {
		if (replace) {
			jdbc.update("UPDATE automation_alerts SET read_at = NOW() WHERE organization_id = ? AND user_id = ? AND automation_key = ? AND read_at IS NULL",
					org, user, a.key());
		}
		jdbc.update("INSERT INTO automation_alerts (id, organization_id, user_id, automation_key, title, body, link, urgent) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
				UUID.randomUUID(), org, user, a.key(), cut(title), body, link, urgent);
	}

	public List<Alert> unread(UUID org, UUID user) {
		return jdbc.query("SELECT * FROM automation_alerts WHERE organization_id = ? AND user_id = ? AND read_at IS NULL ORDER BY created_at DESC, id LIMIT 20",
				(rs, i) -> new Alert(rs.getObject("id", UUID.class), rs.getString("title"), rs.getString("body"), rs.getString("link"), rs.getBoolean("urgent"),
						rs.getTimestamp("created_at").toInstant()), org, user);
	}

	/** Marks one message as read, or all of them when {@code id} is null. */
	public void read(UUID org, UUID user, UUID id) {
		jdbc.update("UPDATE automation_alerts SET read_at = NOW() WHERE organization_id = ? AND user_id = ? AND read_at IS NULL AND (?::uuid IS NULL OR id = ?)",
				org, user, id, id);
	}

	/* ── Email ──────────────────────────────────────────────────────── */

	/** {@code path} is a page of the app, like /app/vendors. */
	public void email(UUID org, Automation a, Person to, String subject, String body, String button, String path) {
		queue(org, a, to.userId(), null, to.email(), "Utessa", subject, body, button, addresses.of(org) + path);
	}

	/** An email to a patient in the practice's name. It has no link into the app. */
	void emailPatient(UUID org, Automation a, UUID reminderId, String to, String practice, String subject, String body) {
		queue(org, a, null, reminderId, to, practice, subject, body, null, null);
	}

	private void queue(UUID org, Automation a, UUID user, UUID reminder, String to, String from, String subject, String body, String button, String link) {
		jdbc.update("INSERT INTO automation_emails (id, organization_id, automation_key, user_id, reminder_id, to_email, from_name, subject, body, button, link) "
				+ "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", UUID.randomUUID(), org, a.key(), user, reminder, to, from, cut(subject), body, button, link);
	}

	@ScheduledJob(key = "automation-emails", name = "Emails of the automations", group = "Automations", every = "60000",
			about = "Sends waiting emails, with 3 tries within an hour.")
	public void sendWaiting() {
		// Each try is saved before it starts: a crash can cost one try, but never sends in a loop.
		List<Email> due = jdbc.query("""
				UPDATE automation_emails SET attempts = attempts + 1,
				  next_try_at = NOW() + CASE attempts WHEN 0 THEN INTERVAL '20 minutes' ELSE INTERVAL '40 minutes' END
				WHERE id IN (SELECT id FROM automation_emails WHERE status = 'QUEUED' AND next_try_at <= NOW() ORDER BY next_try_at LIMIT 200 FOR UPDATE SKIP LOCKED)
				RETURNING *
				""", (rs, i) -> email(rs));
		for (Email e : due) {
			try {
				if (e.attempts() > MAX_TRIES) {
					done(e, "FAILED");
				} else if (!wanted(e)) {
					done(e, "DROPPED");
				} else {
					deliver(e);
					done(e, "SENT");
					JobRun.ok(1);
				}
			} catch (Exception ex) {
				JobRun.problem(e.org(), ex);
				log.warn("Automation email {} was not sent (try {}): {}", e.id(), e.attempts(), ex.getClass().getSimpleName());
				if (e.attempts() >= MAX_TRIES) {
					done(e, "FAILED");
				}
			}
		}
	}

	private static Email email(ResultSet rs) throws SQLException {
		return new Email(rs.getObject("id", UUID.class), rs.getObject("organization_id", UUID.class), rs.getString("automation_key"),
				rs.getObject("reminder_id", UUID.class), rs.getString("to_email"), rs.getString("from_name"), rs.getString("subject"), rs.getString("body"),
				rs.getString("button"), rs.getString("link"), rs.getInt("attempts"));
	}

	/** Not when the module or the automation was turned off meanwhile, or the visit was moved or cancelled. */
	private boolean wanted(Email e) {
		Automation a = Automation.of(e.automation()).orElse(null);
		if (a == null || !store.moduleOn(e.org(), a) || !store.settings(e.org(), a).enabled()) {
			return false;
		}
		return e.reminderId() == null || Boolean.TRUE.equals(jdbc.queryForObject("""
				SELECT EXISTS (SELECT 1 FROM crm_visit_reminders r JOIN crm_appointments v ON v.id = r.appointment_id
				WHERE r.id = ? AND v.starts_at = r.starts_at AND v.starts_at > NOW() AND v.status IN ('SCHEDULED', 'CONFIRMED'))
				""", Boolean.class, e.reminderId()));
	}

	private void done(Email e, String status) {
		jdbc.update("UPDATE automation_emails SET status = ?, body = NULL, done_at = NOW() WHERE id = ?", status, e.id());
		if (e.reminderId() != null) {
			jdbc.update("UPDATE crm_visit_reminders SET status = ? WHERE id = ?", status, e.reminderId());
			if (!"DROPPED".equals(status)) {
				jdbc.update("UPDATE crm_appointments v SET reminder_note = ? FROM crm_visit_reminders r WHERE r.id = ? AND v.id = r.appointment_id AND v.starts_at = r.starts_at",
						"SENT".equals(status) ? "Reminder email sent" : "Reminder email failed: check the email address", e.reminderId());
			}
		}
	}

	private void deliver(Email e) throws Exception {
		if (mail == null) {
			throw new IllegalStateException("Email is not set up");
		}
		MimeMessage message = mail.createMimeMessage();
		MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
		helper.setFrom(mailFrom, e.fromName());
		helper.setTo(e.to());
		helper.setSubject(e.subject());
		helper.setText(e.body() + (e.link() == null ? "" : "\n\n" + e.button() + ": " + e.link()), html(e.body(), e.button(), e.link(), ""));
		mail.send(message);
	}

	/** {@code footer} is HTML. */
	static String html(String body, String buttonText, String link, String footer) {
		String button = link == null ? "" : """
				<p style="margin: 24px 0 0;"><a href="%s" style="background: #03767E; color: #ffffff; text-decoration: none; padding: 10px 20px; border-radius: 5px; font-weight: 600; display: inline-block;">%s</a></p>
				""".formatted(HtmlUtils.htmlEscape(link), HtmlUtils.htmlEscape(buttonText));
		return """
				<!DOCTYPE html>
				<html><head><meta charset="utf-8"></head>
				<body style="font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #f7f8fb; padding: 30px; margin: 0;">
				  <div style="max-width: 520px; margin: 0 auto; background: #ffffff; border-radius: 5px; padding: 28px; border: 1px solid #e5e7eb;">
				    <div style="color: #0f172a; font-size: 15px; line-height: 1.6;">%s</div>
				    %s%s
				  </div>
				</body></html>
				""".formatted(HtmlUtils.htmlEscape(body).replace("\n", "<br>"), button, footer);
	}

	private static String cut(String s) {
		return s.length() <= 255 ? s : s.substring(0, 254) + "…";
	}
}
