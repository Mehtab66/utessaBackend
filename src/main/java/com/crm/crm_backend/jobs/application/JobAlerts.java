package com.crm.crm_backend.jobs.application;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

import com.crm.crm_backend.jobs.application.JobRegistry.Job;
import com.crm.crm_backend.organization.application.PracticeAddresses;

import jakarta.mail.internet.MimeMessage;

/**
 * Emails Utessa's platform admins once when a job fails 3 times in a row or stops running, and once when it works again.
 * An email that can't be sent is tried again a minute later.
 */
@Component
public class JobAlerts {

	private static final Logger log = LoggerFactory.getLogger(JobAlerts.class);
	private static final int FAILURES = 3;
	private static final Duration LATE = Duration.ofMinutes(10);
	private static final Duration STUCK = Duration.ofHours(1);
	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MMM d, yyyy 'at' h:mm a 'UTC'", Locale.US).withZone(ZoneOffset.UTC);

	private final JobRegistry registry;
	private final JdbcTemplate jdbc;
	private final JavaMailSender mail;
	private final PracticeAddresses addresses;
	private final Instant upSince = Instant.now();

	@Value("${app.mail.from:info@utessa.com}")
	private String from;

	private record State(Instant next, Instant runningSince, Instant lastOk, int failures, Instant firstFailed, Instant alerted, String error, int practices) {
	}

	public JobAlerts(JobRegistry registry, JdbcTemplate jdbc, @Autowired(required = false) JavaMailSender mail, PracticeAddresses addresses) {
		this.registry = registry;
		this.jdbc = jdbc;
		this.mail = mail;
		this.addresses = addresses;
	}

	public void check(Instant now) {
		for (Job j : registry.all()) {
			List<State> found = jdbc.query("SELECT next_run_at, CASE WHEN locked_until > NOW() THEN running_since END, last_ok_at, failures, first_failed_at, "
					+ "alerted_at, last_error, last_practices FROM scheduled_jobs WHERE job_key = ? AND paused_at IS NULL",
					(rs, i) -> new State(at(rs.getTimestamp(1)), at(rs.getTimestamp(2)), at(rs.getTimestamp(3)), rs.getInt(4), at(rs.getTimestamp(5)),
							at(rs.getTimestamp(6)), rs.getString(7), rs.getInt(8)), j.key());
			if (!found.isEmpty()) {
				check(j, found.get(0), now);
			}
		}
	}

	private void check(Job j, State s, Instant now) {
		boolean failing = s.failures() >= FAILURES;
		boolean stopped = stopped(s, now);
		if (s.alerted() == null && (failing || stopped)) {
			if (jdbc.update("UPDATE scheduled_jobs SET alerted_at = ? WHERE job_key = ? AND alerted_at IS NULL", Timestamp.from(now), j.key()) == 1
					&& !(failing ? sendFailing(j, s) : sendStopped(j, s))) {
				jdbc.update("UPDATE scheduled_jobs SET alerted_at = NULL WHERE job_key = ?", j.key());
			}
		} else if (s.alerted() != null && !stopped && s.failures() == 0 && s.lastOk() != null && s.lastOk().isAfter(s.alerted())) {
			if (jdbc.update("UPDATE scheduled_jobs SET alerted_at = NULL WHERE job_key = ? AND alerted_at = ?", j.key(), Timestamp.from(s.alerted())) == 1) {
				if (sendRecovered(j, s)) {
					jdbc.update("UPDATE scheduled_jobs SET first_failed_at = NULL WHERE job_key = ? AND failures = 0", j.key());
				} else {
					jdbc.update("UPDATE scheduled_jobs SET alerted_at = ? WHERE job_key = ? AND alerted_at IS NULL", Timestamp.from(s.alerted()), j.key());
				}
			}
		}
	}

	/** Runs for an hour already, or should have started 10 minutes ago. After a start the jobs first get time to catch up. */
	private boolean stopped(State s, Instant now) {
		return s.runningSince() != null ? s.runningSince().isBefore(now.minus(STUCK))
				: s.next().isBefore(now.minus(LATE)) && upSince.isBefore(now.minus(LATE));
	}

	private boolean sendFailing(Job j, State s) {
		return send("Utessa job failing: " + j.name(), "The job \"" + j.name() + "\" failed " + s.failures() + " times in a row.\n\n"
				+ "First failure: " + time(s.firstFailed()) + "\nLast good run: " + time(s.lastOk())
				+ (s.practices() == 0 ? "" : "\nPractices affected: " + s.practices()) + "\nError: " + s.error()
				+ "\n\nIt will keep trying. You will get no more emails about this until it works again.");
	}

	private boolean sendStopped(Job j, State s) {
		return send("Utessa job stopped: " + j.name(), (s.runningSince() != null
				? "The job \"" + j.name() + "\" has been running since " + time(s.runningSince()) + " and is not finished."
				: "The job \"" + j.name() + "\" should have run by " + time(s.next()) + ", but it did not.")
				+ "\n\nThe server may be busy or the job may be stuck. Please check the server.");
	}

	private boolean sendRecovered(Job j, State s) {
		return send("Working again: " + j.name(), "The job \"" + j.name() + "\" is working again since " + time(s.lastOk()) + ". It was not working for "
				+ length(Duration.between(s.firstFailed() == null ? s.alerted() : s.firstFailed(), s.lastOk())) + ".");
	}

	/** False when nobody got it, so it is tried again. */
	private boolean send(String subject, String text) {
		List<String> to = jdbc.queryForList("SELECT email FROM users WHERE platform_role = 'SUPERADMIN' AND email IS NOT NULL", String.class);
		if (mail == null || to.isEmpty()) {
			log.warn("{} (no email sent: {})", subject, mail == null ? "email is not set up" : "there is no platform admin");
			return true;
		}
		String link = addresses.of(null) + "/platform/jobs";
		String html = """
				<!DOCTYPE html>
				<html><head><meta charset="utf-8"></head>
				<body style="font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #f7f8fb; padding: 30px; margin: 0;">
				  <div style="max-width: 480px; margin: 0 auto; background: #ffffff; border-radius: 5px; padding: 28px; border: 1px solid #e5e7eb;">
				    <h2 style="color: #0f172a; margin-top: 0; font-size: 18px;">%s</h2>
				    <p style="color: #475569; font-size: 14px; line-height: 1.5;">%s</p>
				    <p style="margin: 24px 0 0;"><a href="%s" style="background: #03767E; color: #ffffff; text-decoration: none; padding: 10px 20px; border-radius: 5px; font-weight: 600; display: inline-block;">Open scheduled jobs</a></p>
				  </div>
				</body></html>
				""".formatted(HtmlUtils.htmlEscape(subject), HtmlUtils.htmlEscape(text).replace("\n", "<br>"), HtmlUtils.htmlEscape(link));
		int sent = 0;
		for (String address : to) {
			try {
				MimeMessage m = mail.createMimeMessage();
				MimeMessageHelper h = new MimeMessageHelper(m, true, "UTF-8");
				h.setFrom(from, "Utessa");
				h.setTo(address);
				h.setSubject(subject);
				h.setText(text + "\n\n" + link, html);
				mail.send(m);
				sent++;
			} catch (Exception ex) {
				log.warn("Scheduled job email could not be sent: {}", ex.getClass().getSimpleName());
			}
		}
		return sent > 0;
	}

	private static Instant at(Timestamp t) {
		return t == null ? null : t.toInstant();
	}

	private static String time(Instant t) {
		return t == null ? "never" : TIME.format(t);
	}

	private static String length(Duration d) {
		long n = d.toDays() > 1 ? d.toDays() : d.toHours() > 1 ? d.toHours() : Math.max(1, d.toMinutes());
		String unit = d.toDays() > 1 ? "day" : d.toHours() > 1 ? "hour" : "minute";
		return n + " " + unit + (n == 1 ? "" : "s");
	}
}
