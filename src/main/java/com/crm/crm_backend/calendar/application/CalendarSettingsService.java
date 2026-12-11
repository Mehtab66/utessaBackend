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

	public CalendarSettingsService(CalSettingsRepository repo, CalConnectionRepository connections,
			CalAuditRepository auditRepo, CalendarAudit audit, GoogleTokens tokens, GoogleConfig config, UserRepository users,
			GooglePushService push) {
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

	@Transactional(readOnly = true)
	public SettingsResponse get(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, ADMIN_PERM);
		UUID org = p.organizationId();
		List<CalConnection> all = connections.findByOrganizationIdAndProvider(org, CalConnection.PROVIDER_GOOGLE);
		var history = auditRepo.findTop50ByOrganizationIdOrderByCreatedAtDesc(org);
		Map<UUID, String> names = names(Stream.concat(
				all.stream().map(CalConnection::getUserId),
				history.stream().map(h -> h.getSubjectUserId())).toList());
		List<ConnectedPerson> people = all.stream()
				.map(c -> new ConnectedPerson(c.getUserId(), names.get(c.getUserId()), c.getAccountEmail(),
						c.getHostedDomain() != null, c.getStatus(), c.getConnectedAt()))
				.sorted((a, b) -> String.valueOf(a.name()).compareToIgnoreCase(String.valueOf(b.name())))
				.toList();
		List<AuditRow> rows = history.stream()
				.map(h -> new AuditRow(h.getId(), h.getActorName(), names.get(h.getSubjectUserId()), h.getAction(), h.getDetail(), h.getCreatedAt()))
				.toList();
		CalSettings st = repo.findByOrganizationId(org).orElse(null);
		UUID baaBy = st == null ? null : st.getBaaConfirmedBy();
		return new SettingsResponse(config.isConfigured(), googleEnabled(org), people, rows, config.redirectUri(),
				st == null || st.isPatientWorkspaceOnly(), st == null || st.isPatientNeutralTitles(),
				st == null ? null : st.getBaaConfirmedAt(), baaBy == null ? null : names(List.of(baaBy)).get(baaBy));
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
		if (changed) {
			s.setUpdatedByUserId(p.userId());
			repo.save(s);
			audit.record(org, p.userId(), null, CalendarAudit.SETTINGS_CHANGED, what.substring(0, what.length() - 2));
		}
		return get(p);
	}

	/** A person left the practice: end their Google grant and delete the connection. Own transaction (runs after commit). */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public void removeForMember(UUID orgId, UUID userId, UUID actorUserId) {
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
