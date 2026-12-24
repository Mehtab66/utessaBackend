package com.crm.crm_backend.identity.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.util.HtmlUtils;

import com.crm.crm_backend.organization.application.PracticeAddresses;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.shared.exception.ApiException;

import jakarta.mail.internet.MimeMessage;

/**
 * Forgot password. A request always looks the same from outside, so it never tells anyone whether an email has an account.
 * Links work once, for 30 minutes. A reset signs the person out everywhere else.
 */
@Service
public class PasswordResetService {

	private static final Logger log = LoggerFactory.getLogger(PasswordResetService.class);
	private static final SecureRandom RANDOM = new SecureRandom();
	static final Duration TTL = Duration.ofMinutes(30);
	static final int MAX_PER_HOUR = 3;
	private static final String INVALID = "This reset link has expired or was already used. Ask for a new one.";

	public record ResetPreview(String email) {
	}

	private final JdbcTemplate jdbc;
	private final UserRepository users;
	private final PasswordEncoder encoder;
	private final PasswordChangeTracker tracker;
	private final JavaMailSender mail;

	@Value("${app.mail.from:info@utessa.com}")
	private String mailFrom;

	@Autowired
	private PracticeAddresses addresses;

	private final SessionService sessions;
	private final LoginLimiter limiter;

	public PasswordResetService(JdbcTemplate jdbc, UserRepository users, PasswordEncoder encoder, PasswordChangeTracker tracker,
			@Autowired(required = false) JavaMailSender mail, SessionService sessions, LoginLimiter limiter) {
		this.limiter = limiter;
		this.sessions = sessions;
		this.jdbc = jdbc;
		this.users = users;
		this.encoder = encoder;
		this.tracker = tracker;
		this.mail = mail;
	}

	@Transactional
	public void request(String rawEmail) {
		String email = rawEmail == null ? "" : rawEmail.trim().toLowerCase(Locale.ROOT);
		User user = users.findByEmailIgnoreCase(email).orElse(null);
		if (user == null) {
			return; // same answer as a real account
		}
		Integer recent = jdbc.queryForObject(
				"SELECT COUNT(*) FROM password_reset_tokens WHERE user_id = ? AND created_at > ?", Integer.class,
				user.getId(), Timestamp.from(Instant.now().minus(Duration.ofHours(1))));
		if (recent != null && recent >= MAX_PER_HOUR) {
			log.info("Password reset for user {} skipped: too many requests this hour", user.getId());
			return;
		}
		// Only the newest link works
		jdbc.update("UPDATE password_reset_tokens SET used_at = NOW() WHERE user_id = ? AND used_at IS NULL", user.getId());
		byte[] raw = new byte[32];
		RANDOM.nextBytes(raw);
		String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
		jdbc.update("INSERT INTO password_reset_tokens (id, user_id, token_hash, expires_at) VALUES (?, ?, ?, ?)",
				UUID.randomUUID(), user.getId(), hash(token), Timestamp.from(Instant.now().plus(TTL)));
		String link = addresses.ofUser(user.getId()) + "/reset-password?token=" + token;
		String to = user.getEmail();
		String name = user.getFullName();
		afterCommit(() -> send(to, name, link));
	}

	@Transactional(readOnly = true)
	public ResetPreview preview(String token) {
		Map<String, Object> row = findUsable(token, false);
		String email = (String) row.get("email");
		return new ResetPreview(mask(email));
	}

	@Transactional
	public void reset(String token, String password) {
		if (password == null || password.length() < 8 || password.length() > 64) {
			throw ApiException.badRequest("Use a password of at least 8 characters.");
		}
		Map<String, Object> row = findUsable(token, true);
		UUID userId = (UUID) row.get("user_id");
		Instant now = Instant.now();
		// Opening the emailed link proves the person owns the address
		jdbc.update("UPDATE users SET password_hash = ?, email_verified = TRUE, password_changed_at = ?, updated_at = ? WHERE id = ?",
				encoder.encode(password), Timestamp.from(now), Timestamp.from(now), userId);
		jdbc.update("UPDATE password_reset_tokens SET used_at = ? WHERE user_id = ? AND used_at IS NULL", Timestamp.from(now), userId);
		tracker.changed(userId, now);
		sessions.endOthers(userId, null, "PASSWORD_RESET");
		limiter.clear((String) row.get("email"));
		log.info("Password reset for user {}", userId);
	}

	private Map<String, Object> findUsable(String token, boolean lock) {
		if (token == null || token.isBlank() || token.length() > 200) {
			throw ApiException.badRequest(INVALID);
		}
		List<Map<String, Object>> rows = jdbc.queryForList("""
				SELECT t.user_id, u.email FROM password_reset_tokens t JOIN users u ON u.id = t.user_id
				WHERE t.token_hash = ? AND t.used_at IS NULL AND t.expires_at > NOW()""" + (lock ? " FOR UPDATE OF t" : ""), hash(token));
		if (rows.isEmpty()) {
			throw ApiException.badRequest(INVALID);
		}
		return rows.get(0);
	}

	public static String mask(String email) {
		int at = email == null ? -1 : email.indexOf('@');
		if (at < 1) {
			return email;
		}
		String local = email.substring(0, at);
		return local.charAt(0) + "*".repeat(Math.max(1, Math.min(local.length() - 1, 6))) + email.substring(at);
	}

	public static String hash(String token) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private static void afterCommit(Runnable r) {
		if (TransactionSynchronizationManager.isSynchronizationActive()) {
			TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
				@Override
				public void afterCommit() {
					r.run();
				}
			});
		} else {
			r.run();
		}
	}

	private void send(String to, String name, String link) {
		if (mail == null) {
			log.warn("Mail is not set up; password reset email not sent to {}", to);
			return;
		}
		try {
			MimeMessage message = mail.createMimeMessage();
			MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
			helper.setFrom(mailFrom, "Utessa");
			helper.setTo(to);
			helper.setSubject("Reset your Utessa password");
			String hello = name == null || name.isBlank() ? "Hello," : "Hello " + HtmlUtils.htmlEscape(name.split("\\s+")[0]) + ",";
			String html = """
					<!DOCTYPE html>
					<html><head><meta charset="utf-8"></head>
					<body style="font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #f7f8fb; padding: 30px; margin: 0;">
					  <div style="max-width: 480px; margin: 0 auto; background: #ffffff; border-radius: 5px; padding: 32px; border: 1px solid #e5e7eb;">
					    <h2 style="color: #0f172a; margin-top: 0; font-size: 20px;">Reset your password</h2>
					    <p style="color: #475569; font-size: 14px; line-height: 1.5;">%s</p>
					    <p style="color: #475569; font-size: 14px; line-height: 1.5;">We got a request to reset the password for your Utessa account. Click the button to choose a new one.</p>
					    <p style="margin: 24px 0;"><a href="%s" style="background: #03767E; color: #ffffff; text-decoration: none; padding: 12px 22px; border-radius: 5px; font-weight: 600; display: inline-block;">Choose a new password</a></p>
					    <p style="color: #64748b; font-size: 13px; line-height: 1.5;">The link works once and expires in 30 minutes. If you did not ask for this, you can ignore this email; your password stays the same.</p>
					  </div>
					</body></html>
					""".formatted(hello, HtmlUtils.htmlEscape(link));
			helper.setText("Reset your Utessa password: " + link + "\n\nThe link works once and expires in 30 minutes. "
					+ "If you did not ask for this, ignore this email.", html);
			mail.send(message);
			log.info("Sent password reset email to {}", to);
		} catch (Exception ex) {
			log.warn("Password reset email to {} failed: {}", to, ex.getMessage());
		}
	}
}
