package com.crm.crm_backend.identity.application;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.shared.validation.PersonNames;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The signed-in person's own login account (My profile): name, phone, pronouns, photo, password,
 * sign-in sessions and which alerts show under the bell. Everyone can manage their own account;
 * nobody can reach anyone else's here.
 */
@Service
public class AccountService {

	/** Groups of alerts under the bell that a person can hide. */
	public static final Set<String> BELL_TOPICS = Set.of("workspace", "calendar", "projects", "timeclock", "incidents");
	static final int MAX_PHOTO_BYTES = 2 * 1024 * 1024;

	private final JdbcTemplate jdbc;
	private final UserRepository users;
	private final PasswordEncoder encoder;
	private final PasswordChangeTracker passwordChanges;
	private final SessionService sessions;
	private final ObjectMapper json;
	private final TwoStepService twoStep;

	public AccountService(JdbcTemplate jdbc, UserRepository users, PasswordEncoder encoder, PasswordChangeTracker passwordChanges,
			SessionService sessions, ObjectMapper json, TwoStepService twoStep) {
		this.twoStep = twoStep;
		this.jdbc = jdbc;
		this.users = users;
		this.encoder = encoder;
		this.passwordChanges = passwordChanges;
		this.sessions = sessions;
		this.json = json;
	}

	public record Account(UUID userId, String fullName, String email, String phone, String pronouns, boolean hasPhoto,
			Instant photoUpdatedAt, Instant passwordChangedAt, Instant createdAt, Map<String, Boolean> bell,
			TwoStepService.Status twoStep) {
	}

	public record AccountUpdate(String fullName, String phone, String pronouns) {
	}

	public record SessionView(UUID id, String device, String browser, String ipAddress, Instant signedInAt, Instant lastActiveAt,
			boolean current) {
	}

	public record SignInView(boolean success, String reason, String device, String browser, String ipAddress, Instant at) {
	}

	public record Security(Instant passwordChangedAt, List<SessionView> sessions, List<SignInView> signIns) {
	}

	public record Photo(byte[] content, String contentType, Instant updatedAt) {
	}

	@Transactional(readOnly = true)
	public Account account(UserPrincipal p) {
		User u = user(p);
		Map<String, Object> extra = jdbc.queryForMap("SELECT u.pronouns, u.notify_prefs::text AS prefs, u.password_changed_at, "
				+ "ph.updated_at AS photo_at FROM users u LEFT JOIN user_photos ph ON ph.user_id = u.id WHERE u.id = ?", u.getId());
		Timestamp photoAt = (Timestamp) extra.get("photo_at");
		Timestamp pwAt = (Timestamp) extra.get("password_changed_at");
		return new Account(u.getId(), u.getFullName(), u.getEmail(), u.getPhone(), (String) extra.get("pronouns"), photoAt != null,
				photoAt == null ? null : photoAt.toInstant(), pwAt == null ? null : pwAt.toInstant(), u.getCreatedAt(),
				bell((String) extra.get("prefs")), twoStep.status(u.getId(), p.organizationId()));
	}

	@Transactional
	public Account update(UserPrincipal p, AccountUpdate r) {
		User u = user(p);
		String name = PersonNames.requireFullName(r.fullName(), "Name");
		String phone = clean(r.phone(), 50);
		String phoneProblem = com.crm.crm_backend.shared.validation.ContactChecks.phoneError(phone, false, "Phone", false);
		if (!phoneProblem.isEmpty()) {
			throw com.crm.crm_backend.shared.exception.ApiException.badRequest(phoneProblem);
		}
		String pronouns = clean(r.pronouns(), 40);
		List<String> changed = new ArrayList<>();
		if (!name.equals(u.getFullName())) {
			changed.add("Name");
		}
		if (!eq(phone, u.getPhone())) {
			changed.add("Phone");
		}
		String oldPronouns = jdbc.queryForObject("SELECT pronouns FROM users WHERE id = ?", String.class, u.getId());
		if (!eq(pronouns, oldPronouns)) {
			changed.add("Pronouns");
		}
		u.setFullName(name);
		u.setPhone(phone);
		users.saveAndFlush(u);
		jdbc.update("UPDATE users SET pronouns = ? WHERE id = ?", pronouns, u.getId());
		if (!changed.isEmpty()) {
			audit(p, name, "PROFILE_UPDATED", "Changed their own account: " + String.join(", ", changed));
		}
		return account(p);
	}

	/**
	 * Changes the password of a signed-in person. Every other session is signed out; the caller gets a
	 * fresh session for this browser (the old one is ended too, so its token can't be reused).
	 */
	@Transactional
	public User changePassword(UserPrincipal p, String current, String next) {
		User u = user(p);
		if (current == null || !encoder.matches(current, u.getPasswordHash())) {
			throw ApiException.badRequest("Your current password is not right.");
		}
		if (next == null || next.length() < 8 || next.length() > 64) {
			throw ApiException.badRequest("Use a new password of at least 8 characters.");
		}
		if (encoder.matches(next, u.getPasswordHash())) {
			throw ApiException.badRequest("Choose a password that is different from your current one.");
		}
		Instant now = Instant.now();
		jdbc.update("UPDATE users SET password_hash = ?, password_changed_at = ?, updated_at = ? WHERE id = ?",
				encoder.encode(next), Timestamp.from(now), Timestamp.from(now), u.getId());
		passwordChanges.changed(u.getId(), now);
		sessions.endOthers(u.getId(), null, "PASSWORD_CHANGED");
		audit(p, u.getFullName(), "PASSWORD_CHANGED", "Changed their password. Their other devices were signed out.");
		return u;
	}

	@Transactional(readOnly = true)
	public Security security(UserPrincipal p, UUID currentSession) {
		User u = user(p);
		Timestamp pwAt = jdbc.queryForObject("SELECT password_changed_at FROM users WHERE id = ?", Timestamp.class, u.getId());
		List<SessionView> open = sessions.open(u.getId()).stream()
				.map(s -> {
					String[] d = Devices.describe(s.userAgent());
					return new SessionView(s.id(), d[0], d[1], s.ipAddress(), s.createdAt(), s.lastSeenAt(), s.id().equals(currentSession));
				})
				// This device first
				.sorted((a, b) -> Boolean.compare(b.current(), a.current()))
				.toList();
		List<SignInView> history = sessions.signIns(u.getId(), 20).stream()
				.map(e -> {
					String[] d = Devices.describe(e.userAgent());
					return new SignInView(e.success(), e.reason(), d[0], d[1], e.ipAddress(), e.at());
				})
				.toList();
		return new Security(pwAt == null ? null : pwAt.toInstant(), open, history);
	}

	@Transactional
	public void endSession(UserPrincipal p, UUID sessionId) {
		if (!sessions.end(p.userId(), sessionId, "SIGNED_OUT_ELSEWHERE")) {
			throw ApiException.notFound("That session has already ended.");
		}
	}

	@Transactional
	public int endOtherSessions(UserPrincipal p, UUID currentSession) {
		int n = sessions.endOthers(p.userId(), currentSession, "SIGNED_OUT_ELSEWHERE");
		if (n > 0) {
			audit(p, user(p).getFullName(), "SIGNED_OUT_OTHERS", "Signed out of " + n + " other session" + (n == 1 ? "" : "s") + ".");
		}
		return n;
	}

	/* ── Photo ─────────────────────────────────────────────────────── */

	@Transactional
	public Account savePhoto(UserPrincipal p, byte[] content) {
		User u = user(p);
		if (content == null || content.length == 0) {
			throw ApiException.badRequest("Choose a photo.");
		}
		if (content.length > MAX_PHOTO_BYTES) {
			throw ApiException.badRequest("Use a photo smaller than 2 MB.");
		}
		// Trust the bytes, not the file name or the browser's label
		String type = imageType(content);
		if (type == null) {
			throw ApiException.badRequest("Use a JPG, PNG or WebP photo.");
		}
		jdbc.update("INSERT INTO user_photos (user_id, content, content_type, updated_at) VALUES (?, ?, ?, NOW()) "
				+ "ON CONFLICT (user_id) DO UPDATE SET content = EXCLUDED.content, content_type = EXCLUDED.content_type, updated_at = NOW()",
				u.getId(), content, type);
		return account(p);
	}

	@Transactional
	public Account removePhoto(UserPrincipal p) {
		jdbc.update("DELETE FROM user_photos WHERE user_id = ?", user(p).getId());
		return account(p);
	}

	@Transactional(readOnly = true)
	public Photo photo(UserPrincipal p) {
		List<Photo> rows = jdbc.query("SELECT content, content_type, updated_at FROM user_photos WHERE user_id = ?",
				(rs, i) -> new Photo(rs.getBytes("content"), rs.getString("content_type"), rs.getTimestamp("updated_at").toInstant()),
				p.userId());
		if (rows.isEmpty()) {
			throw ApiException.notFound("No photo.");
		}
		return rows.get(0);
	}

	/* ── Bell ──────────────────────────────────────────────────────── */

	@Transactional
	public Account saveBell(UserPrincipal p, Map<String, Boolean> prefs) {
		User u = user(p);
		Map<String, Boolean> clean = new LinkedHashMap<>();
		if (prefs != null) {
			prefs.forEach((k, v) -> {
				if (BELL_TOPICS.contains(k) && v != null) {
					clean.put(k, v);
				}
			});
		}
		try {
			jdbc.update("UPDATE users SET notify_prefs = ?::jsonb WHERE id = ?", json.writeValueAsString(clean), u.getId());
		} catch (com.fasterxml.jackson.core.JsonProcessingException e) {
			throw ApiException.badRequest("Could not save your alert settings.");
		}
		return account(p);
	}

	private Map<String, Boolean> bell(String raw) {
		Map<String, Boolean> out = new LinkedHashMap<>();
		Map<String, Boolean> saved = Map.of();
		try {
			if (raw != null && !raw.isBlank()) {
				saved = json.readValue(raw, new TypeReference<Map<String, Boolean>>() { });
			}
		} catch (Exception ignored) {
			// Bad saved value: fall back to showing everything
		}
		for (String t : List.of("workspace", "calendar", "projects", "timeclock", "incidents")) {
			out.put(t, !Boolean.FALSE.equals(saved.get(t)));
		}
		return out;
	}

	/* ── helpers ───────────────────────────────────────────────────── */

	private User user(UserPrincipal p) {
		if (p == null) {
			throw ApiException.unauthorized("Sign in again.");
		}
		return users.findById(p.userId()).orElseThrow(() -> ApiException.unauthorized("Sign in again."));
	}

	/** A line on the Team page's history, so owners and HR see what changed. */
	private void audit(UserPrincipal p, String actorName, String action, String detail) {
		if (p.organizationId() == null) {
			return;
		}
		jdbc.update("INSERT INTO access_audit (id, organization_id, actor_user_id, actor_name, subject_user_id, subject_email, action, detail) "
				+ "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
				UUID.randomUUID(), p.organizationId(), p.userId(), actorName, p.userId(), p.email(), action, detail);
	}

	static String imageType(byte[] b) {
		if (b.length > 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
			return "image/jpeg";
		}
		if (b.length > 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') {
			return "image/png";
		}
		if (b.length > 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
			return "image/webp";
		}
		return null;
	}

	private static String clean(String v, int max) {
		if (v == null || v.isBlank()) {
			return null;
		}
		String t = v.trim();
		return t.length() > max ? t.substring(0, max) : t;
	}

	private static boolean eq(String a, String b) {
		return a == null ? b == null : a.equals(b);
	}
}
