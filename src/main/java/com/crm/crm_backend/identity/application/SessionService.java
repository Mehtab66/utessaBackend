package com.crm.crm_backend.identity.application;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.crm.crm_backend.shared.security.AppProperties;

/**
 * Sign-in sessions: each login gets a row, and its id goes into the login token. A session that is
 * ended here (signed out, signed out from another device, password changed) is refused on its next
 * request. "Last active" is written at most once a minute per session so requests stay light.
 */
@Service
public class SessionService {

	/** Request attribute holding the current request's session id (for "This device"). */
	public static final String REQUEST_ATTR = "utessa.sessionId";

	static final Duration TOUCH_INTERVAL = Duration.ofMinutes(1);
	private static final Logger log = LoggerFactory.getLogger(SessionService.class);

	private final JdbcTemplate jdbc;
	private final AppProperties props;
	/** Known sessions: whose they are, whether they ended, and when "last active" was last written. */
	private final Map<UUID, State> cache = new ConcurrentHashMap<>();

	private static final class State {
		final UUID userId;
		volatile boolean ended;
		volatile Instant lastWrite;

		State(UUID userId, boolean ended, Instant lastWrite) {
			this.userId = userId;
			this.ended = ended;
			this.lastWrite = lastWrite;
		}
	}

	public record SessionRow(UUID id, String userAgent, String ipAddress, Instant createdAt, Instant lastSeenAt) {
	}

	public record SignInRow(boolean success, String reason, String userAgent, String ipAddress, Instant at) {
	}

	private final PlatformTransactionManager txManager;

	public SessionService(JdbcTemplate jdbc, AppProperties props, PlatformTransactionManager txManager) {
		this.txManager = txManager;
		this.jdbc = jdbc;
		this.props = props;
	}

	/**
	 * Opens a session for a sign-in from the current request. Joins the caller's transaction when it can
	 * write (a person who just accepted an invite isn't saved for anyone else yet); a read-only caller,
	 * like login, gets a transaction of its own.
	 */
	public UUID start(UUID userId, UUID organizationId) {
		if (TransactionSynchronizationManager.isActualTransactionActive() && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
			return insert(userId, organizationId);
		}
		TransactionTemplate tx = new TransactionTemplate(txManager);
		tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		return tx.execute(s -> insert(userId, organizationId));
	}

	private UUID insert(UUID userId, UUID organizationId) {
		UUID id = UUID.randomUUID();
		Instant now = Instant.now();
		Instant expires = now.plusMillis(props.jwt().expirationMs());
		HttpServletRequest req = currentRequest();
		jdbc.update("INSERT INTO user_sessions (id, user_id, organization_id, ip_address, user_agent, created_at, last_seen_at, expires_at) "
				+ "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
				id, userId, organizationId, ip(req), agent(req), Timestamp.from(now), Timestamp.from(now), Timestamp.from(expires));
		cache.put(id, new State(userId, false, now));
		return id;
	}

	/** True when the session was ended (or is unknown), so its token must be refused. */
	public boolean isEnded(UUID sessionId) {
		State s = cache.computeIfAbsent(sessionId, this::load);
		return s == null || s.ended;
	}

	/** Records "last active", at most once a minute per session. */
	public void touch(UUID sessionId) {
		State s = cache.get(sessionId);
		if (s == null || s.ended) {
			return;
		}
		Instant now = Instant.now();
		if (s.lastWrite != null && s.lastWrite.plus(TOUCH_INTERVAL).isAfter(now)) {
			return;
		}
		s.lastWrite = now;
		try {
			jdbc.update("UPDATE user_sessions SET last_seen_at = ? WHERE id = ? AND ended_at IS NULL", Timestamp.from(now), sessionId);
		} catch (RuntimeException ex) {
			log.debug("Could not record session activity for {}", sessionId, ex);
		}
	}

	/** The person's open sessions, most recently used first. */
	public List<SessionRow> open(UUID userId) {
		return jdbc.query("SELECT id, user_agent, ip_address, created_at, last_seen_at FROM user_sessions "
				+ "WHERE user_id = ? AND ended_at IS NULL AND expires_at > NOW() ORDER BY last_seen_at DESC LIMIT 50",
				(rs, i) -> new SessionRow(rs.getObject("id", UUID.class), rs.getString("user_agent"), rs.getString("ip_address"),
						rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("last_seen_at").toInstant()),
				userId);
	}

	/** Ends one of the person's sessions. False when it isn't theirs or was already ended. */
	@Transactional
	public boolean end(UUID userId, UUID sessionId, String reason) {
		int n = jdbc.update("UPDATE user_sessions SET ended_at = NOW(), end_reason = ? WHERE id = ? AND user_id = ? AND ended_at IS NULL",
				reason, sessionId, userId);
		State s = cache.get(sessionId);
		if (s != null && s.userId.equals(userId)) {
			s.ended = true;
		}
		return n > 0;
	}

	/** Ends every session of the person except {@code keep} (null = all). Returns how many ended. */
	@Transactional
	public int endOthers(UUID userId, UUID keep, String reason) {
		int n = keep == null
				? jdbc.update("UPDATE user_sessions SET ended_at = NOW(), end_reason = ? WHERE user_id = ? AND ended_at IS NULL", reason, userId)
				: jdbc.update("UPDATE user_sessions SET ended_at = NOW(), end_reason = ? WHERE user_id = ? AND id <> ? AND ended_at IS NULL",
						reason, userId, keep);
		cache.forEach((id, s) -> {
			if (s.userId.equals(userId) && !id.equals(keep)) {
				s.ended = true;
			}
		});
		return n;
	}

	/** Notes a sign-in attempt on the person's account. Its own transaction, so a refused login is still kept. */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public void recordSignIn(UUID userId, boolean success, String reason) {
		HttpServletRequest req = currentRequest();
		try {
			jdbc.update("INSERT INTO sign_in_events (id, user_id, success, reason, ip_address, user_agent) VALUES (?, ?, ?, ?, ?, ?)",
					UUID.randomUUID(), userId, success, reason, ip(req), agent(req));
			// Keep half a year of history
			jdbc.update("DELETE FROM sign_in_events WHERE user_id = ? AND created_at < NOW() - INTERVAL '180 days'", userId);
		} catch (RuntimeException ex) {
			log.warn("Could not record a sign-in for {}", userId, ex);
		}
	}

	public List<SignInRow> signIns(UUID userId, int limit) {
		return jdbc.query("SELECT success, reason, user_agent, ip_address, created_at FROM sign_in_events WHERE user_id = ? "
				+ "ORDER BY created_at DESC LIMIT ?",
				(rs, i) -> new SignInRow(rs.getBoolean("success"), rs.getString("reason"), rs.getString("user_agent"),
						rs.getString("ip_address"), rs.getTimestamp("created_at").toInstant()),
				userId, limit);
	}

	private State load(UUID sessionId) {
		List<State> rows = jdbc.query("SELECT user_id, ended_at, expires_at, last_seen_at FROM user_sessions WHERE id = ?",
				(rs, i) -> {
					boolean ended = rs.getTimestamp("ended_at") != null || rs.getTimestamp("expires_at").toInstant().isBefore(Instant.now());
					return new State(rs.getObject("user_id", UUID.class), ended, rs.getTimestamp("last_seen_at").toInstant());
				}, sessionId);
		return rows.isEmpty() ? null : rows.get(0);
	}

	private static HttpServletRequest currentRequest() {
		return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a ? a.getRequest() : null;
	}

	/** The caller's address: the first X-Forwarded-For hop when behind a proxy, else the socket address. */
	public static String ip(HttpServletRequest req) {
		if (req == null) {
			return null;
		}
		String fwd = req.getHeader("X-Forwarded-For");
		String ip = fwd != null && !fwd.isBlank() ? fwd.split(",")[0].trim() : req.getRemoteAddr();
		return ip == null ? null : ip.length() > 64 ? ip.substring(0, 64) : ip;
	}

	static String agent(HttpServletRequest req) {
		String ua = req == null ? null : req.getHeader("User-Agent");
		return ua == null ? null : ua.length() > 400 ? ua.substring(0, 400) : ua;
	}
}
