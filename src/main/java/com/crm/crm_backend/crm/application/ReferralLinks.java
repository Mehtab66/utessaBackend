package com.crm.crm_backend.crm.application;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.util.HtmlUtils;

import com.crm.crm_backend.organization.application.PracticeAddresses;
import com.crm.crm_backend.crm.api.dto.NetworkDtos.WaitingReferral;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.LinkInfo;
import com.crm.crm_backend.identity.application.PasswordResetService;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.tenant.TenantContext;

import jakarta.mail.internet.MimeMessage;

/**
 * Secure links for offices that don't use Utessa. The link alone opens nothing: a one-time code is sent to the
 * same saved email. Emails never say who the patient is. The secret sits after the # in the address, so it is
 * never sent to a server in a web request and never reaches a server log.
 */
@Component
public class ReferralLinks {

	private static final Logger log = LoggerFactory.getLogger(ReferralLinks.class);
	private static final SecureRandom RANDOM = new SecureRandom();

	/** Gets our referral. */
	public static final String RECEIVER = "RECEIVER";
	/** Sent us a referral and follows it. */
	public static final String SENDER = "SENDER";

	static final Duration LINK_LIFE = Duration.ofDays(60);
	static final Duration CODE_LIFE = Duration.ofMinutes(15);
	static final Duration SESSION_IDLE = Duration.ofMinutes(30);
	static final int MAX_WRONG_PER_CODE = 5;
	static final int MAX_WRONG_PER_LINK = 10;

	public record Link(UUID id, UUID orgId, UUID referralId, UUID faxId, String audience, String email, String officeName, String token,
			Instant expiresAt, boolean revoked, boolean locked) {

		boolean usable() {
			return !revoked && !locked && expiresAt.isAfter(Instant.now());
		}

		boolean isReceiver() {
			return RECEIVER.equals(audience);
		}
	}

	/** An office that entered its code: which link, and the name the person gave. */
	public record Session(Link link, String person) {

		/** Signs the history, e.g. "Anna Cole (Heart Center)". */
		String actor() {
			return CrmSupport.truncate(person + (link.officeName() == null ? " (outside office)" : " (" + link.officeName() + ")"), 150);
		}
	}

	private final JdbcTemplate jdbc;
	private final TokenCipher cipher;
	private final PracticeLetterhead letterheads;
	private final JavaMailSender mail;
	private final TransactionTemplate ownTx;
	private final String mailFrom;
	private final String baseUrl;
	@Autowired
	private PracticeAddresses addresses;

	public ReferralLinks(JdbcTemplate jdbc, TokenCipher cipher, PracticeLetterhead letterheads, @Autowired(required = false) JavaMailSender mail,
			PlatformTransactionManager tm, @Value("${app.mail.from:}") String mailFrom,
			@Value("${app.frontend-url:${billing.frontend-url:http://localhost:5173}}") String frontendUrl) {
		this.jdbc = jdbc;
		this.cipher = cipher;
		this.letterheads = letterheads;
		this.mail = mail;
		this.ownTx = new TransactionTemplate(tm);
		this.ownTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		this.mailFrom = mailFrom;
		this.baseUrl = frontendUrl.replaceAll("/+$", "");
	}

	// ── is it set up ────────────────────────────────────────────────────

	/** Other people can open our pages: a real https address, not this computer. */
	public boolean isPublic() {
		return baseUrl.startsWith("https://") && !isLocal();
	}

	private boolean isLocal() {
		return baseUrl.matches("https?://(localhost|127\\.0\\.0\\.1)(:\\d+)?(/.*)?");
	}

	/** Why secure links can't be sent, or null. */
	public String problem() {
		if (mail == null || CrmSupport.clean(mailFrom) == null) {
			return "Email is not set up on this server, so secure links can't be sent.";
		}
		return isPublic() || isLocal() ? null : "Utessa needs a secure (https) web address before secure links can be sent.";
	}

	/** Works for testing, but a real office could not open it. */
	public String warning() {
		return problem() == null && isLocal() ? "Utessa runs on this computer only, so an outside office can't open the link yet." : null;
	}

	public void requireReady() {
		String problem = problem();
		if (problem != null) {
			throw ApiException.conflict(problem);
		}
	}

	/** Printed on faxes, so an office can answer online. Null until outside offices can open it. */
	public String answerAddress() {
		return problem() == null && isPublic() ? baseUrl.replaceFirst("^https://", "") + "/referral" : null;
	}

	public String formAddress(String slug) {
		return baseUrl + "/refer/" + slug;
	}

	// ── links ───────────────────────────────────────────────────────────

	/** The referral's working link for this email, made longer; or a new one that replaces the old. */
	public Link ensure(UUID orgId, UUID referralId, String audience, String email, String officeName, String by) {
		Link now = active(orgId, referralId);
		if (now != null && now.audience().equals(audience) && now.email().equalsIgnoreCase(email)) {
			jdbc.update("UPDATE crm_referral_links SET expires_at = ?, email_error = NULL WHERE id = ?", in(LINK_LIFE), now.id());
			return byId(now.id());
		}
		revoke(orgId, referralId);
		return create(orgId, referralId, null, audience, email, officeName, by);
	}

	/** For a web form that is not a referral yet. */
	public Link forForm(UUID orgId, UUID faxId, String email, String officeName) {
		return create(orgId, null, faxId, SENDER, email, officeName, null);
	}

	private Link create(UUID orgId, UUID referralId, UUID faxId, String audience, String email, String officeName, String by) {
		UUID id = UUID.randomUUID();
		String token = secret();
		jdbc.update("INSERT INTO crm_referral_links (id, organization_id, referral_id, fax_id, audience, email, office_name, token_hash, token_enc, "
				+ "created_by_name, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", id, orgId, referralId, faxId, audience,
				email.trim().toLowerCase(Locale.ROOT), CrmSupport.truncate(officeName, 255), PasswordResetService.hash(token), cipher.encrypt(token),
				CrmSupport.truncate(by, 150), in(LINK_LIFE));
		return byId(id);
	}

	/** The office that sent a web form can follow the referral staff made from it. */
	public void formBecameReferral(UUID orgId, UUID faxId, UUID referralId) {
		jdbc.update("UPDATE crm_referral_links SET referral_id = ? WHERE organization_id = ? AND fax_id = ? AND referral_id IS NULL",
				referralId, orgId, faxId);
	}

	public void revoke(UUID orgId, UUID referralId) {
		jdbc.update("UPDATE crm_referral_links SET revoked_at = NOW() WHERE organization_id = ? AND referral_id = ? AND revoked_at IS NULL",
				orgId, referralId);
	}

	/** The referral is now in the office's own Utessa account: the link opens nothing any more and says so. */
	public void moved(UUID orgId, UUID referralId) {
		jdbc.update("UPDATE crm_referral_links SET moved_at = NOW(), revoked_at = NOW() WHERE organization_id = ? AND referral_id = ? AND revoked_at IS NULL",
				orgId, referralId);
	}

	public boolean isMoved(UUID linkId) {
		return Boolean.TRUE.equals(jdbc.queryForObject("SELECT moved_at IS NOT NULL FROM crm_referral_links WHERE id = ?", Boolean.class, linkId));
	}

	/** How many referrals this email got by secure link, from any practice. */
	public int received(String email) {
		Integer n = jdbc.queryForObject("SELECT COUNT(DISTINCT referral_id) FROM crm_referral_links WHERE audience = 'RECEIVER' AND LOWER(email) = LOWER(?)",
				Integer.class, email);
		return n == null ? 0 : n;
	}

	/** Referrals that still need something from this person, sent to their proven email by a link that still works. */
	List<WaitingReferral> waiting(UUID userId, UUID ownOrg) {
		record Row(UUID id, UUID org, Instant sentAt, Instant openedAt, String token) {
		}
		return jdbc.query("SELECT l.id, l.organization_id, l.created_at, l.opened_at, l.token_enc FROM crm_referral_links l "
				+ "JOIN users u ON LOWER(u.email) = LOWER(l.email) AND u.email_verified JOIN crm_referrals r ON r.id = l.referral_id "
				+ "WHERE u.id = ? AND l.audience = 'RECEIVER' AND l.organization_id <> ? AND l.revoked_at IS NULL AND l.locked_at IS NULL "
				+ "AND l.expires_at > NOW() AND r.closed_at IS NULL AND r.status NOT IN ('DECLINED', 'REPORT_RECEIVED') ORDER BY l.created_at DESC", (rs, i) -> new Row(rs.getObject(1, UUID.class),
						rs.getObject(2, UUID.class), rs.getTimestamp(3).toInstant(), instant(rs, "opened_at"), rs.getString(5)), userId, ownOrg)
				.stream().map(w -> new WaitingReferral(w.id(), TenantContext.callAs(w.org(), () -> letterheads.of(w.org()).name()), w.sentAt(),
						w.openedAt(), cipher.decrypt(w.token()))).toList();
	}

	/** The link that opens this referral right now, or null. */
	public Link active(UUID orgId, UUID referralId) {
		return jdbc.query(SELECT + "WHERE organization_id = ? AND referral_id = ? AND revoked_at IS NULL", ReferralLinks::map2, orgId, referralId)
				.stream().map(this::open).filter(Link::usable).findFirst().orElse(null);
	}

	/** The newest link, for the referral page. */
	public LinkInfo info(UUID orgId, UUID referralId) {
		return jdbc.query("SELECT l.*, l.audience = 'RECEIVER' AND NOT EXISTS (SELECT 1 FROM users u WHERE LOWER(u.email) = LOWER(l.email)) AS needs_account "
				+ "FROM crm_referral_links l WHERE l.organization_id = ? AND l.referral_id = ? ORDER BY l.created_at DESC LIMIT 1", (rs, i) -> {
			Instant expires = rs.getTimestamp("expires_at").toInstant();
			String state = rs.getTimestamp("moved_at") != null ? "MOVED" : rs.getTimestamp("revoked_at") != null ? "CANCELLED" : rs.getTimestamp("locked_at") != null ? "LOCKED"
					: expires.isBefore(Instant.now()) ? "EXPIRED" : rs.getTimestamp("opened_at") != null ? "OPENED" : "SENT";
			return new LinkInfo(rs.getString("email"), state, rs.getTimestamp("created_at").toInstant(), expires, instant(rs, "last_opened_at"),
					rs.getString("last_opened_by"), rs.getString("email_error"), rs.getBoolean("needs_account"));
		}, orgId, referralId).stream().findFirst().orElse(null);
	}

	// ── opening ─────────────────────────────────────────────────────────

	/** Finds a link by its secret and locks the row, so guesses can't run side by side. */
	public Link byToken(String token) {
		if (token == null || token.length() < 20 || token.length() > 200) {
			throw notValid();
		}
		return jdbc.query(SELECT + "WHERE token_hash = ? FOR UPDATE", ReferralLinks::map2, PasswordResetService.hash(token)).stream().findFirst()
				.map(this::open).orElseThrow(ReferralLinks::notValid);
	}

	public void sendCode(Link link) {
		requireUsable(link);
		limit("code-gap", link.id().toString(), 1, Duration.ofSeconds(20), "A code was just sent. Please wait a moment before you ask for another.");
		limit("code", link.id().toString(), 6, Duration.ofHours(1), "Too many codes were sent. Please try again in an hour.");
		String code = code();
		jdbc.update("UPDATE crm_referral_link_codes SET used_at = NOW() WHERE link_id = ? AND used_at IS NULL", link.id());
		jdbc.update("INSERT INTO crm_referral_link_codes (id, link_id, code_hash, expires_at) VALUES (?, ?, ?, ?)", UUID.randomUUID(), link.id(),
				codeHash(code, link.id()), in(CODE_LIFE));
		mailCode(link.orgId(), link.email(), code);
	}

	/**
	 * Checks the code and starts a session. Call it in a transaction that keeps its changes when an
	 * ApiException is thrown, so wrong codes are counted.
	 */
	public String open(Link link, String code, String person) {
		requireUsable(link);
		String name = CrmSupport.clean(person);
		if (name == null || name.length() > 100) {
			throw ApiException.badRequest("Enter your name.");
		}
		record Row(UUID id, String hash, int wrong) {
		}
		Row row = jdbc.query("SELECT id, code_hash, wrong FROM crm_referral_link_codes WHERE link_id = ? AND used_at IS NULL AND expires_at > NOW() "
				+ "ORDER BY created_at DESC LIMIT 1", (rs, i) -> new Row(rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3)), link.id())
				.stream().findFirst().orElse(null);
		if (row == null || row.wrong() >= MAX_WRONG_PER_CODE) {
			throw ApiException.badRequest("This code has expired. Ask for a new one.");
		}
		if (!same(row.hash(), codeHash(code == null ? "" : code.replaceAll("\\s", ""), link.id()))) {
			jdbc.update("UPDATE crm_referral_link_codes SET wrong = wrong + 1 WHERE id = ?", row.id());
			jdbc.update("UPDATE crm_referral_links SET wrong_codes = wrong_codes + 1, "
					+ "locked_at = CASE WHEN wrong_codes + 1 >= ? THEN NOW() ELSE locked_at END WHERE id = ?", MAX_WRONG_PER_LINK, link.id());
			throw ApiException.badRequest(row.wrong() + 1 >= MAX_WRONG_PER_CODE ? "Wrong code. Ask for a new one." : "Wrong code. Please check the email and try again.");
		}
		jdbc.update("UPDATE crm_referral_link_codes SET used_at = NOW() WHERE id = ?", row.id());
		jdbc.update("UPDATE crm_referral_links SET wrong_codes = 0, opened_at = COALESCE(opened_at, NOW()), last_opened_at = NOW(), last_opened_by = ? "
				+ "WHERE id = ?", name, link.id());
		return startSession(link, name);
	}

	/** {@code link}: null when the referral already moved into the account; then {@code movedTo} is the referral there. */
	record OwnLink(Link link, UUID movedTo) {
	}

	/**
	 * A link sent to the email this signed-in owner proved before, so no second code is needed. Same rule as for
	 * {@link #waiting}: the email decides, and somebody else's link looks like one that does not exist.
	 */
	OwnLink ownLink(UUID linkId, UUID userId, UUID ownOrg) {
		Link link = jdbc.query(SELECT + "l WHERE id = ? AND audience = 'RECEIVER' AND organization_id <> ? AND EXISTS (SELECT 1 FROM users u "
				+ "WHERE u.id = ? AND u.email_verified AND LOWER(u.email) = LOWER(l.email)) FOR UPDATE", ReferralLinks::map2, linkId, ownOrg, userId)
				.stream().findFirst().map(this::open).orElseThrow(() -> ApiException.notFound(
						"This referral was not sent to the email you sign in with. Sign in with the email that got the link."));
		if (!isMoved(linkId)) {
			requireUsable(link);
			return new OwnLink(link, null);
		}
		return new OwnLink(null, jdbc.queryForList("SELECT receiver_referral_id FROM crm_referral_shares WHERE sender_org_id = ? AND sender_referral_id = ? "
				+ "AND receiver_org_id = ?", UUID.class, link.orgId(), link.referralId(), ownOrg).stream().findFirst()
				.orElseThrow(() -> ApiException.notFound("Referral not found.")));
	}

	/** Opens the link for its owner inside Utessa. Check with {@link #ownLink} first. */
	String openSignedIn(Link link, String person) {
		jdbc.update("UPDATE crm_referral_links SET opened_at = COALESCE(opened_at, NOW()), last_opened_at = NOW(), last_opened_by = ? WHERE id = ?",
				person, link.id());
		return startSession(link, person);
	}

	private String startSession(Link link, String name) {
		jdbc.update("DELETE FROM crm_referral_link_sessions WHERE expires_at < NOW() - INTERVAL '1 day'");
		String session = secret();
		jdbc.update("INSERT INTO crm_referral_link_sessions (id, link_id, token_hash, person_name, expires_at) VALUES (?, ?, ?, ?, ?)",
				UUID.randomUUID(), link.id(), PasswordResetService.hash(session), name, in(SESSION_IDLE));
		return session;
	}

	/** The office behind a session; 401 when it ended, so the page asks for a new code. Each use keeps it open 30 minutes more, 8 hours at most. */
	public Session session(String token) {
		record Found(UUID linkId, String person) {
		}
		Found f = token == null || token.length() > 200 ? null : jdbc.query("UPDATE crm_referral_link_sessions SET expires_at = ? "
				+ "WHERE token_hash = ? AND expires_at > NOW() AND created_at > NOW() - INTERVAL '8 hours' RETURNING link_id, person_name",
				(rs, i) -> new Found(rs.getObject(1, UUID.class), rs.getString(2)), in(SESSION_IDLE), PasswordResetService.hash(token))
				.stream().findFirst().orElse(null);
		Link link = f == null ? null : byId(f.linkId());
		if (link == null || !link.usable()) {
			throw ApiException.unauthorized("For safety this page was closed. Please ask for a new code.");
		}
		return new Session(link, f.person());
	}

	public void requireUsable(Link link) {
		if (!link.usable()) {
			throw new ApiException(HttpStatus.GONE, link.revoked() ? "The practice cancelled this link."
					: link.locked() ? "This link is locked after too many wrong codes. Please call the practice for a new one."
							: "This link has expired. Please call the practice for a new one.");
		}
	}

	// ── emails ──────────────────────────────────────────────────────────

	/** Sends now. When the mail server refuses, nothing is saved and the person sees why. */
	public void mailNow(Link link, String subject, String text, String button) {
		requireReady();
		try {
			send(link.orgId(), link.email(), subject, text, button, url(link), null);
		} catch (Exception ex) {
			log.warn("Secure link email for link {} failed: {}", link.id(), ex.getMessage());
			throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "The email could not be sent. Check the address and try again.");
		}
	}

	/** Sends once the change is saved. A failure shows on the referral page. */
	public void mailLater(Link link, String subject, String text, String button) {
		Runnable r = () -> {
			String error = null;
			try {
				send(link.orgId(), link.email(), subject, text, button, url(link), null);
			} catch (Exception ex) {
				log.warn("Secure link email for link {} failed: {}", link.id(), ex.getMessage());
				error = "The last email could not be sent.";
			}
			String result = error;
			ownTx.executeWithoutResult(s -> jdbc.update("UPDATE crm_referral_links SET email_error = ? WHERE id = ?", result, link.id()));
		};
		if (!TransactionSynchronizationManager.isSynchronizationActive()) {
			r.run();
			return;
		}
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override
			public void afterCommit() {
				r.run();
			}
		});
	}

	/** A notice to a practice that uses Utessa, once the change is saved. It opens a page that needs a sign-in. */
	public void noticeLater(UUID orgId, String to, String subject, String text, String button, String path) {
		String address = addresses.of(orgId);
		Runnable r = () -> {
			try {
				send(null, to, subject, text, button, address + path, null);
			} catch (Exception ex) {
				log.warn("Notice email failed: {}", ex.getMessage());
			}
		};
		if (problem() != null) {
			return;
		}
		if (!TransactionSynchronizationManager.isSynchronizationActive()) {
			r.run();
			return;
		}
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override
			public void afterCommit() {
				r.run();
			}
		});
	}

	void mailCode(UUID orgId, String email, String code) {
		try {
			send(orgId, email, "Your code for " + letterheads.of(orgId).name(), "Type this code on the page you have open. It works for 15 minutes.", null, null, code);
		} catch (Exception ex) {
			log.warn("One-time code email failed: {}", ex.getMessage());
			throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "The code could not be sent. Please try again in a few minutes, or call the practice.");
		}
	}

	private String url(Link link) {
		return baseUrl + "/referral#" + link.token();
	}

	/** {@code orgId} null: from Utessa itself, to a practice with an account. */
	private void send(UUID orgId, String to, String subject, String text, String button, String url, String code) throws Exception {
		if (mail == null) {
			throw new IllegalStateException("Mail is not set up");
		}
		var practice = orgId == null ? new PracticeLetterhead.Letterhead("Utessa", null, null) : letterheads.of(orgId);
		MimeMessage message = mail.createMimeMessage();
		MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
		helper.setFrom(mailFrom, orgId == null ? "Utessa" : practice.name().replaceAll("[\\r\\n]", " ") + " (Utessa)");
		helper.setTo(to);
		helper.setSubject(subject.replaceAll("[\\r\\n]", " "));
		String foot = code != null ? "If you did not ask for this code, you can ignore this email. Never share the code."
				: orgId == null ? "For privacy this email has no patient details. Sign in to Utessa to see them."
				: "For privacy this email has no patient details. You will need a one-time code, which we send to this address. "
						+ "Not expecting this? Call " + practice.name() + (practice.phone() == null ? "" : " at " + practice.phone()) + " before you open it.";
		String main = code != null
				? "<p style=\"margin: 24px 0; font-size: 28px; letter-spacing: 6px; font-weight: 600; color: #0f172a;\">" + code + "</p>"
				: "<p style=\"margin: 24px 0;\"><a href=\"" + HtmlUtils.htmlEscape(url) + "\" style=\"background: #03767E; color: #ffffff; text-decoration: none; "
						+ "padding: 12px 22px; border-radius: 5px; font-weight: 600; display: inline-block;\">" + HtmlUtils.htmlEscape(button) + "</a></p>";
		String html = """
				<!DOCTYPE html>
				<html><head><meta charset="utf-8"></head>
				<body style="font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #f7f8fb; padding: 30px; margin: 0;">
				  <div style="max-width: 480px; margin: 0 auto; background: #ffffff; border-radius: 5px; padding: 32px; border: 1px solid #e5e7eb;">
				    <h2 style="color: #0f172a; margin-top: 0; font-size: 20px;">%s</h2>
				    <p style="color: #475569; font-size: 14px; line-height: 1.5;">%s</p>
				    %s
				    <p style="color: #64748b; font-size: 13px; line-height: 1.5;">%s</p>
				  </div>
				</body></html>
				""".formatted(HtmlUtils.htmlEscape(subject), HtmlUtils.htmlEscape(text), main, HtmlUtils.htmlEscape(foot));
		helper.setText(subject + "\n\n" + text + "\n\n" + (code != null ? code : url) + "\n\n" + foot, html);
		mail.send(message);
	}

	// ── limits, secrets ─────────────────────────────────────────────────

	/** Counts one use and refuses when there were too many. Saved on its own, so refused tries count too. */
	public void limit(String kind, String value, int max, Duration window, String message) {
		String key = PasswordResetService.hash(kind + "|" + value);
		Boolean ok = ownTx.execute(s -> {
			jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))", rs -> {
			}, key);
			jdbc.update("DELETE FROM crm_outside_limits WHERE created_at < NOW() - INTERVAL '1 day'");
			Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM crm_outside_limits WHERE key_hash = ? AND created_at > ?", Integer.class, key,
					Timestamp.from(Instant.now().minus(window)));
			if (n != null && n >= max) {
				return false;
			}
			jdbc.update("INSERT INTO crm_outside_limits (key_hash) VALUES (?)", key);
			return true;
		});
		if (!Boolean.TRUE.equals(ok)) {
			throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, message);
		}
	}

	static String secret() {
		byte[] raw = new byte[32];
		RANDOM.nextBytes(raw);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
	}

	static String code() {
		return String.format("%06d", RANDOM.nextInt(1_000_000));
	}

	static String codeHash(String code, UUID of) {
		return PasswordResetService.hash(of + ":" + code);
	}

	static boolean same(String a, String b) {
		return MessageDigest.isEqual(a.getBytes(), b.getBytes());
	}

	static Timestamp in(Duration d) {
		return Timestamp.from(Instant.now().plus(d));
	}

	private static ApiException notValid() {
		return ApiException.notFound("This link is not valid. Check that you copied all of it.");
	}

	private static final String SELECT = "SELECT id, organization_id, referral_id, fax_id, audience, email, office_name, token_enc, expires_at, "
			+ "revoked_at, locked_at FROM crm_referral_links ";

	private Link byId(UUID id) {
		return open(jdbc.queryForObject(SELECT + "WHERE id = ?", ReferralLinks::map2, id));
	}

	private Link open(Link l) {
		return new Link(l.id(), l.orgId(), l.referralId(), l.faxId(), l.audience(), l.email(), l.officeName(), cipher.decrypt(l.token()), l.expiresAt(),
				l.revoked(), l.locked());
	}

	private static Link map2(ResultSet rs, int i) throws SQLException {
		return new Link(rs.getObject("id", UUID.class), rs.getObject("organization_id", UUID.class), rs.getObject("referral_id", UUID.class),
				rs.getObject("fax_id", UUID.class), rs.getString("audience"), rs.getString("email"), rs.getString("office_name"),
				rs.getString("token_enc"), rs.getTimestamp("expires_at").toInstant(), rs.getTimestamp("revoked_at") != null,
				rs.getTimestamp("locked_at") != null);
	}

	private static Instant instant(ResultSet rs, String col) throws SQLException {
		Timestamp t = rs.getTimestamp(col);
		return t == null ? null : t.toInstant();
	}
}
