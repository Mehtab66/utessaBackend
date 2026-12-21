package com.crm.crm_backend.mail.application;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.calendar.api.CalendarDtos.AuthorizeResponse;
import com.crm.crm_backend.calendar.application.CalendarAudit;
import com.crm.crm_backend.calendar.application.CalendarSettingsService;
import com.crm.crm_backend.calendar.application.GoogleCalendarService.CallbackResult;
import com.crm.crm_backend.calendar.application.GoogleClient;
import com.crm.crm_backend.calendar.application.GoogleClient.GoogleApiException;
import com.crm.crm_backend.calendar.application.GoogleConfig;
import com.crm.crm_backend.calendar.application.GoogleTokens;
import com.crm.crm_backend.calendar.application.MicrosoftClient;
import com.crm.crm_backend.calendar.application.MicrosoftClient.MicrosoftApiException;
import com.crm.crm_backend.calendar.application.MicrosoftConfig;
import com.crm.crm_backend.calendar.application.MicrosoftTokens;
import com.crm.crm_backend.calendar.application.TeamMailConnector;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.crm.application.TokenCipher;
import com.crm.crm_backend.mail.api.MailDtos.PersonView;
import com.crm.crm_backend.mail.api.MailDtos.TeamAdminView;
import com.crm.crm_backend.mail.api.MailDtos.TeamMailboxRequest;
import com.crm.crm_backend.mail.api.MailDtos.TeamMailboxView;
import com.crm.crm_backend.mail.domain.MailMailbox;
import com.crm.crm_backend.mail.infrastructure.MailMailboxRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Shared team mailboxes (Inbox phase 3), such as info@ or referrals@ the practice. An owner or admin signs in to
 * the shared address once (email only, no calendar) and chooses who on the team can use it. Members read, answer,
 * assign and close its emails; nobody else can see them.
 */
@Service
public class MailTeamService implements TeamMailConnector {

	private static final Logger log = LoggerFactory.getLogger(MailTeamService.class);
	/** Owners and admins manage team mailboxes. */
	static final String ADMIN_PERM = "settings";
	private static final SecureRandom RANDOM = new SecureRandom();
	private static final long STATE_TTL_SECONDS = 600;

	private final CalConnectionRepository connections;
	private final MailMailboxRepository mailboxes;
	private final MailAccess access;
	private final MailSyncService sync;
	private final GoogleClient googleClient;
	private final GoogleTokens googleTokens;
	private final GoogleConfig googleConfig;
	private final MicrosoftClient msClient;
	private final MicrosoftTokens msTokens;
	private final MicrosoftConfig msConfig;
	private final CalendarSettingsService settings;
	private final TokenCipher cipher;
	private final CalendarAudit audit;

	public MailTeamService(CalConnectionRepository connections, MailMailboxRepository mailboxes, MailAccess access,
			MailSyncService sync, GoogleClient googleClient, GoogleTokens googleTokens, GoogleConfig googleConfig,
			MicrosoftClient msClient, MicrosoftTokens msTokens, MicrosoftConfig msConfig, CalendarSettingsService settings,
			TokenCipher cipher, CalendarAudit audit) {
		this.connections = connections;
		this.mailboxes = mailboxes;
		this.access = access;
		this.sync = sync;
		this.googleClient = googleClient;
		this.googleTokens = googleTokens;
		this.googleConfig = googleConfig;
		this.msClient = msClient;
		this.msTokens = msTokens;
		this.msConfig = msConfig;
		this.settings = settings;
		this.cipher = cipher;
		this.audit = audit;
	}

	static boolean canManage(UserPrincipal p) {
		return RoleGuard.has(p, ADMIN_PERM);
	}

	private static void requireManager(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, MailService.PERM);
		if (!canManage(p)) {
			throw ApiException.forbidden("Only owners and admins can set up team mailboxes.");
		}
	}

	private boolean googleAvailable(UUID org) {
		return googleConfig.isConfigured() && settings.googleEnabled(org);
	}

	private boolean microsoftAvailable(UUID org) {
		return msConfig.isConfigured() && settings.microsoftEnabled(org);
	}

	// ── manage ───────────────────────────────────────────────────────────

	@Transactional(readOnly = true)
	public TeamAdminView list(UserPrincipal p) {
		requireManager(p);
		UUID org = p.organizationId();
		List<TeamMailboxView> out = new ArrayList<>();
		for (MailMailbox b : mailboxes.findByOrganizationIdAndTeamTrueOrderByNameAsc(org)) {
			out.add(view(b));
		}
		List<PersonView> people = access.practicePeople(org).stream().map(x -> new PersonView(x.id(), x.name(), x.email())).toList();
		return new TeamAdminView(out, people, googleAvailable(org), microsoftAvailable(org));
	}

	private TeamMailboxView view(MailMailbox b) {
		CalConnection c = connections.findById(b.getConnectionId()).orElse(null);
		boolean connected = c != null && c.isConnected();
		return new TeamMailboxView(b.getId(), b.getName(), b.getAccountEmail(), b.getProvider(), connected,
				connected ? b.getLastSyncError() : (c == null ? null : c.getLastError()), b.getSyncStatus(), b.getLastSyncedAt(),
				access.members(b.getId()).stream().map(x -> new PersonView(x.id(), x.name(), x.email())).toList());
	}

	/** The sign-in link for a shared address. The person picks the shared account on Google's or Microsoft's screen. */
	public AuthorizeResponse connectUrl(UserPrincipal p, String provider) {
		requireManager(p);
		String which = provider == null ? "" : provider.toUpperCase(Locale.ROOT);
		byte[] nonce = new byte[12];
		RANDOM.nextBytes(nonce);
		String tail = String.join("|", p.organizationId().toString(), p.userId().toString(),
				String.valueOf(Instant.now().getEpochSecond() + STATE_TTL_SECONDS), HexFormat.of().formatHex(nonce));
		if (CalConnection.PROVIDER_GOOGLE.equals(which)) {
			if (!googleAvailable(p.organizationId())) {
				throw ApiException.conflict("Google connections are turned off for your practice.");
			}
			return new AuthorizeResponse(googleClient.authorizeTeamMailUrl(cipher.sign(GOOGLE_STATE + "|" + tail)));
		}
		if (CalConnection.PROVIDER_MICROSOFT.equals(which)) {
			if (!microsoftAvailable(p.organizationId())) {
				throw ApiException.conflict("Microsoft 365 connections are turned off for your practice.");
			}
			return new AuthorizeResponse(msClient.authorizeTeamMailUrl(cipher.sign(MICROSOFT_STATE + "|" + tail)));
		}
		throw ApiException.badRequest("Choose Google or Microsoft.");
	}

	/** Renames a team mailbox and sets who can use it. */
	@Transactional
	public TeamMailboxView update(UserPrincipal p, UUID id, TeamMailboxRequest r) {
		requireManager(p);
		MailMailbox b = teamBox(p, id);
		if (r == null) {
			throw ApiException.badRequest("Nothing to change.");
		}
		if (r.name() != null) {
			String name = r.name().trim();
			if (name.isEmpty() || name.length() > 120) {
				throw ApiException.badRequest("Give the mailbox a name of up to 120 characters.");
			}
			b.setName(name);
			mailboxes.save(b);
		}
		if (r.memberIds() != null) {
			Set<UUID> ids = new LinkedHashSet<>(r.memberIds());
			for (UUID u : ids) {
				if (u == null || !access.inPractice(p.organizationId(), u)) {
					throw ApiException.badRequest("Choose people from your practice.");
				}
			}
			access.setMembers(p.organizationId(), b.getId(), ids);
			audit.record(p.organizationId(), p.userId(), null, CalendarAudit.TEAM_MAILBOX_MEMBERS,
					b.getAccountEmail() + ": " + ids.size() + (ids.size() == 1 ? " member" : " members"));
		}
		return view(b);
	}

	/** Removes a team mailbox: ends the sign-in and deletes the copied emails from Utessa (not from the mailbox). */
	@Transactional
	public void remove(UserPrincipal p, UUID id) {
		requireManager(p);
		MailMailbox b = teamBox(p, id);
		CalConnection c = connections.findById(b.getConnectionId()).orElse(null);
		String email = b.getAccountEmail();
		if (c != null) {
			if (CalConnection.PROVIDER_GOOGLE.equals(c.getProvider())) {
				googleTokens.revokeAndDelete(c);
			} else {
				connections.delete(c);
			}
		} else {
			mailboxes.delete(b);
		}
		audit.record(p.organizationId(), p.userId(), null, CalendarAudit.TEAM_MAILBOX_REMOVED, email);
	}

	private MailMailbox teamBox(UserPrincipal p, UUID id) {
		return mailboxes.findById(id).filter(b -> b.isTeam() && b.getOrganizationId().equals(p.organizationId()))
				.orElseThrow(() -> ApiException.notFound("Team mailbox not found."));
	}

	// ── sign-in callback (runs from the calendar callback, without a Utessa session) ──

	@Override
	@Transactional
	public CallbackResult connectTeamMailbox(String provider, UUID orgId, UUID userId, String code) {
		boolean google = CalConnection.PROVIDER_GOOGLE.equals(provider);
		String service = google ? "Google" : "Microsoft";
		JsonNode token;
		try {
			token = google ? googleClient.exchangeCode(code) : msClient.exchangeTeamMailCode(code);
		} catch (GoogleApiException | MicrosoftApiException ex) {
			log.warn("Team mailbox sign-in failed: {}", ex.getMessage());
			return new CallbackResult(false, service + " sign-in failed: " + ex.getMessage());
		}
		String granted = token.path("scope").asText("");
		boolean mailOk = google
				? granted.contains(GoogleClient.SCOPE_GMAIL_READ) && granted.contains(GoogleClient.SCOPE_GMAIL_SEND)
				: MicrosoftClient.hasMail(granted) && MicrosoftClient.hasSend(granted);
		if (!mailOk) {
			if (google) {
				googleClient.revoke(token.path("access_token").asText(null));
			}
			return new CallbackResult(false, "Utessa needs to read and send email for the team mailbox. "
					+ "Connect again and accept every permission.");
		}
		if (token.path("refresh_token").asText("").isBlank()) {
			return new CallbackResult(false, service + " did not give Utessa lasting access. Connect again.");
		}
		JsonNode claims = GoogleClient.idTokenClaims(token.path("id_token").asText(null));
		String subject = google ? claims.path("sub").asText(null) : claims.path("oid").asText(claims.path("sub").asText(null));
		String email = google ? claims.path("email").asText(null)
				: claims.path("email").asText(claims.path("preferred_username").asText(null));
		if (subject == null || subject.isBlank()) {
			return new CallbackResult(false, service + " did not say which account was used. Connect again.");
		}
		CalConnection team = null;
		for (CalConnection x : connections.findAnyByAccount(orgId, provider, subject)) {
			if (!x.isTeam()) {
				// Someone's own email must never become visible to the team by mistake.
				if (google) {
					googleClient.revoke(token.path("access_token").asText(null));
				}
				return new CallbackResult(false, (email == null ? "This account" : email)
						+ " is connected in Utessa as a person's own email, so it can't be a team mailbox. "
						+ "Sign in with the shared address instead.");
			}
			team = x;
		}
		boolean added = team == null;
		if (added) {
			team = new CalConnection();
			team.setOrganizationId(orgId);
			team.setUserId(userId);
			team.setProvider(provider);
			team.setPurpose(CalConnection.PURPOSE_TEAM);
		}
		if (google) {
			googleTokens.apply(team, token);
		} else {
			msTokens.apply(team, token);
		}
		team.setAccountSubject(subject);
		team.setAccountEmail(email == null ? null : email.toLowerCase(Locale.ROOT));
		team.setAccountName(claims.path("name").asText(null));
		team.setStatus(CalConnection.CONNECTED);
		team.setLastError(null);
		team.setConnectedAt(Instant.now());
		team = connections.save(team);
		MailMailbox box = sync.ensureMailbox(team);
		if (box != null && added) {
			// The person who connected it starts as its first member (the mailbox row must be written first).
			mailboxes.flush();
			access.addMember(orgId, box.getId(), userId);
		}
		audit.record(orgId, userId, null, CalendarAudit.TEAM_MAILBOX_CONNECTED,
				(team.getAccountEmail() == null ? service + " account" : team.getAccountEmail()) + (added ? "" : " (connected again)"));
		return new CallbackResult(true, "The team mailbox " + (team.getAccountEmail() == null ? "" : team.getAccountEmail() + " ")
				+ "is connected. Choose who can use it in the Inbox.");
	}
}
