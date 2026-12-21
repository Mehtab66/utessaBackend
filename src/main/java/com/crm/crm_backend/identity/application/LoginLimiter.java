package com.crm.crm_backend.identity.application;

import java.util.Locale;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.shared.exception.ApiException;

/**
 * Stops password guessing: after 5 wrong passwords for an email, sign-in waits 15 minutes. Unknown
 * emails behave the same, so this never tells anyone whether an account exists. Resetting the password
 * by email unlocks at once.
 */
@Component
public class LoginLimiter {

	static final int MAX_WRONG = 5;

	private final JdbcTemplate jdbc;

	public LoginLimiter(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	@Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
	public void check(String email) {
		Integer n = jdbc.queryForObject(
				"SELECT COUNT(*) FROM login_failures WHERE email_hash = ? AND created_at > NOW() - INTERVAL '15 minutes'", Integer.class, key(email));
		if (n != null && n >= MAX_WRONG) {
			throw new ApiException(HttpStatus.TOO_MANY_REQUESTS,
					"Too many wrong passwords. Wait 15 minutes, or use \"Forgot password\" to set a new one.");
		}
	}

	/** Its own transaction, so a refused sign-in is still counted. */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public void wrongPassword(String email) {
		jdbc.update("DELETE FROM login_failures WHERE created_at < NOW() - INTERVAL '1 day'");
		jdbc.update("INSERT INTO login_failures (email_hash) VALUES (?)", key(email));
	}

	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public void clear(String email) {
		jdbc.update("DELETE FROM login_failures WHERE email_hash = ?", key(email));
	}

	private static String key(String email) {
		return PasswordResetService.hash(email.trim().toLowerCase(Locale.ROOT));
	}
}
