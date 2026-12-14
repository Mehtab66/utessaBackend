package com.crm.crm_backend.identity.application;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.crm.application.TokenCipher;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Two-step sign-in: after the password, a 6-digit code from an authenticator app (or a one-time
 * backup code). The authenticator key is stored encrypted; backup codes and sign-in tickets only
 * as hashes. Each person turns it on for themself on My profile; an owner or admin can turn it
 * off for someone who lost their phone and their backup codes.
 */
@Service
public class TwoStepService {

	static final Duration CHALLENGE_TTL = Duration.ofMinutes(5);
	static final int MAX_ATTEMPTS = 5;
	static final int BACKUP_CODES = 10;
	private static final String CODE_ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789";
	private static final SecureRandom RANDOM = new SecureRandom();

	private final JdbcTemplate jdbc;
	private final UserRepository users;
	private final PasswordEncoder encoder;
	private final TokenCipher cipher;
	private final TwoStepPolicy policy;

	public TwoStepService(JdbcTemplate jdbc, UserRepository users, PasswordEncoder encoder, TokenCipher cipher, TwoStepPolicy policy) {
		this.policy = policy;
		this.jdbc = jdbc;
		this.users = users;
		this.encoder = encoder;
		this.cipher = cipher;
	}

	/** requiredByPractice: the practice requires two-step sign-in, so it can't be turned off. */
	public record Status(boolean enabled, Instant enabledAt, int backupCodesLeft, boolean requiredByPractice) {
	}

	public record Setup(String secret, String otpauthUrl) {
	}

	public record BackupCodes(List<String> codes) {
	}

	@Transactional(readOnly = true)
	public Status status(UUID userId, UUID organizationId) {
		Map<String, Object> row = jdbc.queryForMap("SELECT totp_secret_enc IS NOT NULL AS on_, totp_enabled_at FROM users WHERE id = ?", userId);
		Integer left = jdbc.queryForObject("SELECT COUNT(*) FROM user_backup_codes WHERE user_id = ? AND used_at IS NULL", Integer.class, userId);
		Timestamp at = (Timestamp) row.get("totp_enabled_at");
		return new Status(Boolean.TRUE.equals(row.get("on_")), at == null ? null : at.toInstant(), left == null ? 0 : left,
				policy.required(organizationId));
	}

	public boolean enabled(UUID userId) {
		return Boolean.TRUE.equals(jdbc.queryForObject("SELECT totp_secret_enc IS NOT NULL FROM users WHERE id = ?", Boolean.class, userId));
	}

	/** Starts setup: a new key the person adds to their authenticator app. Not active until confirmed. */
	@Transactional
	public Setup setup(UserPrincipal p) {
		User u = user(p);
		if (enabled(u.getId())) {
			throw ApiException.conflict("Two-step sign-in is already on.");
		}
		String secret = Totp.newSecret();
		jdbc.update("UPDATE users SET totp_pending_enc = ? WHERE id = ?", cipher.encrypt(secret), u.getId());
		String label = URLEncoder.encode("Utessa:" + u.getEmail(), StandardCharsets.UTF_8).replace("+", "%20");
		String url = "otpauth://totp/" + label + "?secret=" + secret + "&issuer=Utessa&algorithm=SHA1&digits=6&period=30";
		return new Setup(group(secret), url);
	}

	/** Confirms setup with a first code from the app, turns two-step on and returns the backup codes. */
	@Transactional
	public BackupCodes enable(UserPrincipal p, String code) {
		User u = user(p);
		String enc = jdbc.queryForObject("SELECT totp_pending_enc FROM users WHERE id = ?", String.class, u.getId());
		String secret = cipher.decrypt(enc);
		if (secret == null) {
			throw ApiException.badRequest("Start the setup again.");
		}
		long step = Totp.match(secret, clean(code), Totp.step(Instant.now().getEpochSecond()), -1);
		if (step < 0) {
			throw ApiException.badRequest("That code is not right. Check the time on your phone and try the newest code.");
		}
		jdbc.update("UPDATE users SET totp_secret_enc = ?, totp_pending_enc = NULL, totp_enabled_at = NOW(), totp_last_step = ? WHERE id = ?",
				cipher.encrypt(secret), step, u.getId());
		changed(u.getId());
		audit(p, u, "TWO_STEP_ON", "Turned on two-step sign-in.");
		return new BackupCodes(newBackupCodes(u.getId()));
	}

	/** Turns two-step off for the signed-in person. Needs their password. */
	@Transactional
	public void disable(UserPrincipal p, String password) {
		User u = user(p);
		checkPassword(u, password);
		if (policy.required(p.organizationId())) {
			throw ApiException.forbidden("Your practice requires two-step sign-in, so it can't be turned off.");
		}
		clear(u.getId());
		audit(p, u, "TWO_STEP_OFF", "Turned off two-step sign-in.");
	}

	@Transactional
	public BackupCodes regenerate(UserPrincipal p, String password) {
		User u = user(p);
		checkPassword(u, password);
		if (!enabled(u.getId())) {
			throw ApiException.badRequest("Turn on two-step sign-in first.");
		}
		audit(p, u, "BACKUP_CODES_RENEWED", "Made new backup codes. The old ones stopped working.");
		return new BackupCodes(newBackupCodes(u.getId()));
	}

	/** An owner or admin turns two-step off for someone in the practice (lost phone and backup codes). */
	@Transactional
	public void resetFor(UUID userId) {
		clear(userId);
	}

	/* ── Sign-in ───────────────────────────────────────────────────── */

	/** After a right password: a single-use ticket for the code step. Its own transaction (login is read-only). */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public String startChallenge(UUID userId) {
		byte[] raw = new byte[32];
		RANDOM.nextBytes(raw);
		String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
		jdbc.update("DELETE FROM two_step_challenges WHERE user_id = ? AND (used_at IS NOT NULL OR expires_at < NOW())", userId);
		jdbc.update("INSERT INTO two_step_challenges (id, user_id, token_hash, expires_at) VALUES (?, ?, ?, ?)",
				UUID.randomUUID(), userId, PasswordResetService.hash(token), Timestamp.from(Instant.now().plus(CHALLENGE_TTL)));
		return token;
	}

	/** Result of the code step: who signed in, or why it was refused. */
	public record Verdict(UUID userId, boolean ok, boolean usedBackupCode, boolean ticketDead, String message) {
	}

	/**
	 * Checks the code for a sign-in ticket. Five wrong codes end the ticket. Saved in its own
	 * transaction so a wrong try still counts even though the request then fails.
	 */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public Verdict verifyChallenge(String token, String rawCode) {
		if (token == null || token.isBlank() || token.length() > 200) {
			return new Verdict(null, false, false, true, "Your sign-in timed out. Sign in again.");
		}
		List<Map<String, Object>> rows = jdbc.queryForList(
				"SELECT id, user_id, attempts FROM two_step_challenges WHERE token_hash = ? AND used_at IS NULL AND expires_at > NOW() FOR UPDATE",
				PasswordResetService.hash(token));
		if (rows.isEmpty()) {
			return new Verdict(null, false, false, true, "Your sign-in timed out. Sign in again.");
		}
		UUID id = (UUID) rows.get(0).get("id");
		UUID userId = (UUID) rows.get(0).get("user_id");
		int attempts = ((Number) rows.get(0).get("attempts")).intValue();

		String code = clean(rawCode);
		boolean backup = false;
		boolean ok = false;
		if (code.matches("\\d{6}")) {
			Map<String, Object> u = jdbc.queryForMap("SELECT totp_secret_enc, totp_last_step FROM users WHERE id = ? FOR UPDATE", userId);
			String secret = cipher.decrypt((String) u.get("totp_secret_enc"));
			long last = u.get("totp_last_step") == null ? -1 : ((Number) u.get("totp_last_step")).longValue();
			long step = secret == null ? -1 : Totp.match(secret, code, Totp.step(Instant.now().getEpochSecond()), last);
			if (step >= 0) {
				jdbc.update("UPDATE users SET totp_last_step = ? WHERE id = ?", step, userId);
				ok = true;
			}
		} else if (!code.isEmpty()) {
			int used = jdbc.update("UPDATE user_backup_codes SET used_at = NOW() WHERE user_id = ? AND code_hash = ? AND used_at IS NULL",
					userId, backupHash(userId, code));
			ok = used > 0;
			backup = ok;
		}
		if (ok) {
			jdbc.update("UPDATE two_step_challenges SET used_at = NOW() WHERE id = ?", id);
			return new Verdict(userId, true, backup, false, null);
		}
		attempts++;
		boolean dead = attempts >= MAX_ATTEMPTS;
		jdbc.update("UPDATE two_step_challenges SET attempts = ?, used_at = ? WHERE id = ?", attempts, dead ? Timestamp.from(Instant.now()) : null, id);
		return new Verdict(userId, false, false, dead, dead ? "Too many wrong codes. Sign in again." : "That code is not right. Try again.");
	}

	/* ── helpers ───────────────────────────────────────────────────── */

	private List<String> newBackupCodes(UUID userId) {
		jdbc.update("DELETE FROM user_backup_codes WHERE user_id = ?", userId);
		List<String> codes = new ArrayList<>();
		for (int i = 0; i < BACKUP_CODES; i++) {
			StringBuilder sb = new StringBuilder();
			for (int j = 0; j < 10; j++) {
				sb.append(CODE_ALPHABET.charAt(RANDOM.nextInt(CODE_ALPHABET.length())));
			}
			String code = sb.substring(0, 5) + "-" + sb.substring(5);
			codes.add(code);
			jdbc.update("INSERT INTO user_backup_codes (id, user_id, code_hash) VALUES (?, ?, ?)", UUID.randomUUID(), userId,
					backupHash(userId, code));
		}
		return codes;
	}

	/** Drops the remembered on/off state now and again after the change is saved. */
	private void changed(UUID userId) {
		policy.evictUser(userId);
		if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
			org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
					new org.springframework.transaction.support.TransactionSynchronization() {
						@Override
						public void afterCommit() {
							policy.evictUser(userId);
						}
					});
		}
	}

	private void clear(UUID userId) {
		changed(userId);
		jdbc.update("UPDATE users SET totp_secret_enc = NULL, totp_pending_enc = NULL, totp_enabled_at = NULL, totp_last_step = NULL WHERE id = ?", userId);
		jdbc.update("DELETE FROM user_backup_codes WHERE user_id = ?", userId);
		jdbc.update("DELETE FROM two_step_challenges WHERE user_id = ?", userId);
	}

	/** Backup codes are hashed with the person's id, so the same code means nothing on another account. */
	static String backupHash(UUID userId, String code) {
		return PasswordResetService.hash(userId + ":" + code.replace("-", "").toLowerCase());
	}

	private static String clean(String code) {
		return code == null ? "" : code.replaceAll("\\s", "").toLowerCase();
	}

	private static String group(String secret) {
		return secret.replaceAll("(.{4})(?!$)", "$1 ");
	}

	private void checkPassword(User u, String password) {
		if (password == null || !encoder.matches(password, u.getPasswordHash())) {
			throw ApiException.badRequest("Your password is not right.");
		}
	}

	private User user(UserPrincipal p) {
		if (p == null) {
			throw ApiException.unauthorized("Sign in again.");
		}
		return users.findById(p.userId()).orElseThrow(() -> ApiException.unauthorized("Sign in again."));
	}

	private void audit(UserPrincipal p, User u, String action, String detail) {
		if (p.organizationId() == null) {
			return;
		}
		jdbc.update("INSERT INTO access_audit (id, organization_id, actor_user_id, actor_name, subject_user_id, subject_email, action, detail) "
				+ "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
				UUID.randomUUID(), p.organizationId(), p.userId(), u.getFullName(), u.getId(), u.getEmail(), action, detail);
	}
}
