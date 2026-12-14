package com.crm.crm_backend.calendar.application;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.calendar.api.CalendarDtos.AuditRow;
import com.crm.crm_backend.calendar.api.CalendarDtos.ConnectedPerson;
import com.crm.crm_backend.calendar.api.CalendarDtos.SettingsRequest;
import com.crm.crm_backend.calendar.api.CalendarDtos.SettingsResponse;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.domain.CalSettings;
import com.crm.crm_backend.calendar.infrastructure.CalAuditRepository;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.calendar.infrastructure.CalSettingsRepository;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Practice-wide calendar settings (owner/admin). The admin view lists who connected which Google account
 * and the history, but never anyone's calendars or events.
 */
@Service
public class CalendarSettingsService {

	static final String ADMIN_PERM = "settings";

	private final CalSettingsRepository repo;
	private final CalConnectionRepository connections;
	private final CalAuditRepository auditRepo;
	private final CalendarAudit audit;
	private final GoogleTokens tokens;
	private final GoogleConfig config;
	private final UserRepository users;
	private final GooglePushService push;
	private final MeetingSummarizer summarizer;
	private final MicrosoftConfig microsoftConfig;
	/** Phase 8: ends a Microsoft connection (set by the Microsoft service, which depends on this one). */
	private java.util.function.Consumer<CalConnection> microsoftDisconnect;

	public void setMicrosoftDisconnect(java.util.function.Consumer<CalConnection> disconnect) {
		this.microsoftDisconnect = disconnect;
	}

	private final ZoomConfig zoomConfig;
	/** Ends a Zoom connection (set by the Zoom service, which depends on this one). */
	private java.util.function.Consumer<CalConnection> zoomDisconnect;

	public void setZoomDisconnect(java.util.function.Consumer<CalConnection> disconnect) {
		this.zoomDisconnect = disconnect;
	}

	public CalendarSettingsService(CalSettingsRepository repo, CalConnectionRepository connections,
			CalAuditRepository auditRepo, CalendarAudit audit, GoogleTokens tokens, GoogleConfig config, UserRepository users,
			GooglePushService push, MeetingSummarizer summarizer, MicrosoftConfig microsoftConfig, ZoomConfig zoomConfig) {
		this.zoomConfig = zoomConfig;
		this.zoomDisconnect = c -> connections.delete(c);
		this.summarizer = summarizer;
		this.microsoftDisconnect = c -> connections.delete(c);
		this.microsoftConfig = microsoftConfig;
		this.push = push;
		this.repo = repo;
		this.connections = connections;
		this.auditRepo = auditRepo;
		this.audit = audit;
		this.tokens = tokens;
		this.config = config;
		this.users = users;
	}

	/** Google connections are allowed unless the practice turned them off. */
	@Transactional(readOnly = true)
	public boolean googleEnabled(UUID orgId) {
		return repo.findByOrganizationId(orgId).map(CalSettings::isGoogleEnabled).orElse(true);
	}

	/** The practice's rules for meetings linked to patients. */
	public record PatientRules(boolean baaConfirmed, boolean workspaceOnly, boolean neutralTitles) {
	}

	@Transactional(readOnly = true)
	public PatientRules patientRules(UUID orgId) {
		return repo.findByOrganizationId(orgId)
				.map(s -> new PatientRules(s.getBaaConfirmedAt() != null, s.isPatientWorkspaceOnly(), s.isPatientNeutralTitles()))
				.orElse(new PatientRules(false, true, true));
	}

	/**
	 * The practice's AI meeting notes rules. {@code active} = turned on with both BAAs (Google and the AI provider)
	 * confirmed; removing either BAA stops AI notes at once.
	 */
	public record AiRules(boolean enabled, boolean googleBaa, boolean aiBaa, boolean patientMeetings, int keepDays) {
		public boolean active() {
			return enabled && googleBaa && aiBaa;
		}
	}

	@Transactional(readOnly = true)
	public AiRules aiRules(UUID orgId) {
		return repo.findByOrganizationId(orgId)
				.map(s -> new AiRules(s.isAiNotesEnabled(), s.getBaaConfirmedAt() != null, s.getAiBaaConfirmedAt() != null,
						s.isAiPatientMeetings(), s.getTranscriptKeepDays()))
				.orElse(new AiRules(false, false, false, false, 0));
	}

	/** Microsoft connections are allowed unless the practice turned them off. */
	@Transactional(readOnly = true)
	public boolean microsoftEnabled(UUID orgId) {
		return repo.findByOrganizationId(orgId).map(CalSettings::isMicrosoftEnabled).orElse(true);
	}

	/** Zoom connections are allowed unless the practice turned them off. */
	@Transactional(readOnly = true)
	public boolean zoomEnabled(UUID orgId) {
		return repo.findByOrganizationId(orgId).map(CalSettings::isZoomEnabled).orElse(true);
	}

	@Transactional(readOnly = true)
	public SettingsResponse get(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, ADMIN_PERM);
		UUID org = p.organizationId();
		List<CalConnection> all = new java.util.ArrayList<>(connections.findByOrganizationIdAndProvider(org, CalConnection.PROVIDER_GOOGLE));
		all.addAll(connections.findByOrganizationIdAndProvider(org, CalConnection.PROVIDER_MICROSOFT));
		all.addAll(connections.findByOrganizationIdAndProvider(org, CalConnection.PROVIDER_ZOOM));
		var history = auditRepo.findTop50ByOrganizationIdOrderByCreatedAtDesc(org);
		Map<UUID, String> names = names(Stream.concat(
				all.stream().map(CalConnection::getUserId),
				history.stream().map(h -> h.getSubjectUserId())).toList());
		List<ConnectedPerson> people = all.stream()
				.map(c -> new ConnectedPerson(c.getUserId(), names.get(c.getUserId()), c.getAccountEmail(),
						c.getHostedDomain() != null, c.getStatus(), c.getConnectedAt(), c.getProvider()))
				.sorted((a, b) -> String.valueOf(a.name()).compareToIgnoreCase(String.valueOf(b.name())))
				.toList();
		List<AuditRow> rows = history.stream()
				.map(h -> new AuditRow(h.getId(), h.getActorName(), names.get(h.getSubjectUserId()), h.getAction(), h.getDetail(), h.getCreatedAt()))
				.toList();
		CalSettings st = repo.findByOrganizationId(org).orElse(null);
		UUID baaBy = st == null ? null : st.getBaaConfirmedBy();
		UUID aiBaaBy = st == null ? null : st.getAiBaaConfirmedBy();
		return new SettingsResponse(config.isConfigured(), googleEnabled(org), people, rows, config.redirectUri(),
				st == null || st.isPatientWorkspaceOnly(), st == null || st.isPatientNeutralTitles(),
				st == null ? null : st.getBaaConfirmedAt(), baaBy == null ? null : names(List.of(baaBy)).get(baaBy),
				summarizer.configured(), st != null && st.isAiNotesEnabled(), st == null ? null : st.getAiBaaConfirmedAt(),
				aiBaaBy == null ? null : names(List.of(aiBaaBy)).get(aiBaaBy), st != null && st.isAiPatientMeetings(),
				st == null ? 0 : st.getTranscriptKeepDays(), microsoftConfig.isConfigured(), microsoftEnabled(org),
				microsoftConfig.redirectUri(), zoomConfig.isConfigured(), zoomEnabled(org), zoomConfig.redirectUri());
	}

	/** Turning Google off disconnects everyone in the practice and ends each grant at Google. */
	@Transactional
	public SettingsResponse update(UserPrincipal p, SettingsRequest r) {
		RoleGuard.requireOrgAccess(p, ADMIN_PERM);
		UUID org = p.organizationId();
		CalSettings s = repo.findByOrganizationId(org).orElseGet(() -> {
			CalSettings n = new CalSettings();
			n.setOrganizationId(org);
			return n;
		});
		boolean next = r.googleEnabled();
		if (s.isGoogleEnabled() != next || s.getId() == null) {
			int removed = 0;
			if (!next) {
				for (CalConnection c : connections.findByOrganizationIdAndProvider(org, CalConnection.PROVIDER_GOOGLE)) {
					push.stopAll(c.getId());
					tokens.revokeAndDelete(c);
					removed++;
				}
			}
			s.setGoogleEnabled(next);
			s.setUpdatedByUserId(p.userId());
			repo.save(s);
			audit.record(org, p.userId(), null, CalendarAudit.SETTINGS_CHANGED, next
					? "Turned on Google Calendar connections"
					: "Turned off Google Calendar connections" + (removed > 0 ? "; disconnected " + removed + (removed == 1 ? " person" : " people") : ""));
		}
		boolean changed = false;
		StringBuilder what = new StringBuilder();
		if (r.patientWorkspaceOnly() != null && r.patientWorkspaceOnly() != s.isPatientWorkspaceOnly()) {
			s.setPatientWorkspaceOnly(r.patientWorkspaceOnly());
			what.append(r.patientWorkspaceOnly() ? "Patient meetings need a Google Workspace account; " : "Patient meetings allowed from personal Google accounts; ");
			changed = true;
		}
		if (r.patientNeutralTitles() != null && r.patientNeutralTitles() != s.isPatientNeutralTitles()) {
			s.setPatientNeutralTitles(r.patientNeutralTitles());
			what.append(r.patientNeutralTitles() ? "Neutral titles for patient meetings turned on; " : "Neutral titles for patient meetings turned off; ");
			changed = true;
		}
		if (r.baaConfirmed() != null && r.baaConfirmed() != (s.getBaaConfirmedAt() != null)) {
			s.setBaaConfirmedAt(r.baaConfirmed() ? Instant.now() : null);
			s.setBaaConfirmedBy(r.baaConfirmed() ? p.userId() : null);
			what.append(r.baaConfirmed() ? "Confirmed the Google BAA is signed; " : "Removed the Google BAA confirmation (patient meetings blocked); ");
			changed = true;
		}
		if (r.aiBaaConfirmed() != null && r.aiBaaConfirmed() != (s.getAiBaaConfirmedAt() != null)) {
			s.setAiBaaConfirmedAt(r.aiBaaConfirmed() ? Instant.now() : null);
			s.setAiBaaConfirmedBy(r.aiBaaConfirmed() ? p.userId() : null);
			what.append(r.aiBaaConfirmed() ? "Confirmed the AI provider BAA is signed; " : "Removed the AI provider BAA confirmation; ");
			changed = true;
		}
		if (r.aiPatientMeetings() != null && r.aiPatientMeetings() != s.isAiPatientMeetings()) {
			s.setAiPatientMeetings(r.aiPatientMeetings());
			what.append(r.aiPatientMeetings() ? "AI notes allowed for patient meetings (with consent); " : "AI notes turned off for patient meetings; ");
			changed = true;
		}
		if (r.transcriptKeepDays() != null && r.transcriptKeepDays() != s.getTranscriptKeepDays()) {
			if (r.transcriptKeepDays() < 0 || r.transcriptKeepDays() > 30) {
				throw ApiException.badRequest("Keep transcripts for 0 to 30 days.");
			}
			s.setTranscriptKeepDays(r.transcriptKeepDays());
			what.append(r.transcriptKeepDays() == 0 ? "Transcripts are no longer kept; "
					: "Transcripts kept for " + r.transcriptKeepDays() + (r.transcriptKeepDays() == 1 ? " day; " : " days; "));
			changed = true;
		}
		if (r.aiNotesEnabled() != null && r.aiNotesEnabled() != s.isAiNotesEnabled()) {
			if (r.aiNotesEnabled()) {
				if (!summarizer.configured()) {
					throw ApiException.badRequest("AI isn't set up on the server yet (no AI key).");
				}
				if (s.getBaaConfirmedAt() == null || s.getAiBaaConfirmedAt() == null) {
					throw ApiException.badRequest("Confirm both BAAs first: Google Workspace and the AI provider.");
				}
			}
			s.setAiNotesEnabled(r.aiNotesEnabled());
			what.append(r.aiNotesEnabled() ? "Turned on AI meeting notes; " : "Turned off AI meeting notes; ");
			changed = true;
		}
		if (s.isAiNotesEnabled() && (s.getBaaConfirmedAt() == null || s.getAiBaaConfirmedAt() == null)) {
			// A BAA confirmation was removed: AI notes stop at once.
			s.setAiNotesEnabled(false);
			what.append("Turned off AI meeting notes (a BAA confirmation was removed); ");
			changed = true;
		}
		if (r.microsoftEnabled() != null && r.microsoftEnabled() != s.isMicrosoftEnabled()) {
			int removed = 0;
			if (!r.microsoftEnabled()) {
				for (CalConnection c : connections.findByOrganizationIdAndProvider(org, CalConnection.PROVIDER_MICROSOFT)) {
					microsoftDisconnect.accept(c);
					removed++;
				}
			}
			s.setMicrosoftEnabled(r.microsoftEnabled());
			what.append(r.microsoftEnabled() ? "Turned on Microsoft 365 calendar connections; "
					: "Turned off Microsoft 365 calendar connections" + (removed > 0 ? " and disconnected " + removed
							+ (removed == 1 ? " person" : " people") : "") + "; ");
			changed = true;
		}
		if (r.zoomEnabled() != null && r.zoomEnabled() != s.isZoomEnabled()) {
			int removed = 0;
			if (!r.zoomEnabled()) {
				for (CalConnection c : connections.findByOrganizationIdAndProvider(org, CalConnection.PROVIDER_ZOOM)) {
					zoomDisconnect.accept(c);
					removed++;
				}
			}
			s.setZoomEnabled(r.zoomEnabled());
			what.append(r.zoomEnabled() ? "Turned on Zoom; " : "Turned off Zoom" + (removed > 0 ? " and disconnected " + removed
					+ (removed == 1 ? " person" : " people") : "") + "; ");
			changed = true;
		}
		if (changed) {
			s.setUpdatedByUserId(p.userId());
			repo.save(s);
			audit.record(org, p.userId(), null, CalendarAudit.SETTINGS_CHANGED, what.substring(0, what.length() - 2));
		}
		return get(p);
	}

	/**
	 * Confirms (or removes) only the AI provider BAA, from the AI tools pages. Changes nothing else in the
	 * calendar settings. Removing it also stops AI meeting notes.
	 */
	@Transactional
	public void setAiBaa(UserPrincipal p, boolean confirmed) {
		RoleGuard.requireOrgAccess(p, ADMIN_PERM);
		UUID org = p.organizationId();
		CalSettings s = repo.findByOrganizationId(org).orElseGet(() -> {
			CalSettings n = new CalSettings();
			n.setOrganizationId(org);
			return n;
		});
		if (confirmed == (s.getAiBaaConfirmedAt() != null) && s.getId() != null) {
			return;
		}
		s.setAiBaaConfirmedAt(confirmed ? Instant.now() : null);
		s.setAiBaaConfirmedBy(confirmed ? p.userId() : null);
		String what = confirmed ? "Confirmed the AI provider BAA is signed" : "Removed the AI provider BAA confirmation";
		if (!confirmed && s.isAiNotesEnabled()) {
			s.setAiNotesEnabled(false);
			what += "; Turned off AI meeting notes (a BAA confirmation was removed)";
		}
		s.setUpdatedByUserId(p.userId());
		repo.save(s);
		audit.record(org, p.userId(), null, CalendarAudit.SETTINGS_CHANGED, what);
	}

	/** A person left the practice: end their Google grant and delete the connection. Own transaction (runs after commit). */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public void removeForMember(UUID orgId, UUID userId, UUID actorUserId) {
		connections.findByOrganizationIdAndUserIdAndProvider(orgId, userId, CalConnection.PROVIDER_ZOOM).ifPresent(c -> {
			String email = c.getAccountEmail();
			zoomDisconnect.accept(c);
			audit.record(orgId, actorUserId, userId, CalendarAudit.REMOVED_WITH_MEMBER, email + " (Zoom)");
		});
		connections.findByOrganizationIdAndUserIdAndProvider(orgId, userId, CalConnection.PROVIDER_MICROSOFT).ifPresent(c -> {
			String email = c.getAccountEmail();
			microsoftDisconnect.accept(c);
			audit.record(orgId, actorUserId, userId, CalendarAudit.REMOVED_WITH_MEMBER, email + " (Microsoft 365)");
		});
		connections.findByOrganizationIdAndUserIdAndProvider(orgId, userId, CalConnection.PROVIDER_GOOGLE).ifPresent(c -> {
			String email = c.getAccountEmail();
			push.stopAll(c.getId());
			tokens.revokeAndDelete(c);
			audit.record(orgId, actorUserId, userId, CalendarAudit.REMOVED_WITH_MEMBER, email);
		});
	}

	private Map<UUID, String> names(List<UUID> ids) {
		List<UUID> clean = ids.stream().filter(Objects::nonNull).distinct().toList();
		if (clean.isEmpty()) {
			// Mutable on purpose: callers look up null ids (settings changes have no subject person).
			return new java.util.HashMap<>();
		}
		return users.findAllById(clean).stream().collect(Collectors.toMap(User::getId, User::getFullName, (a, b) -> a, java.util.HashMap::new));
	}
}
