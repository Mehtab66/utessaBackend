package com.crm.crm_backend.projects.application;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.projects.api.PmDtos.MemberRequest;
import com.crm.crm_backend.projects.api.PmDtos.MemberView;
import com.crm.crm_backend.projects.domain.PmProject;
import com.crm.crm_backend.projects.domain.PmProjectInvite;
import com.crm.crm_backend.projects.domain.PmProjectMember;
import com.crm.crm_backend.projects.infrastructure.PmProjectInviteRepository;
import com.crm.crm_backend.projects.infrastructure.PmProjectMemberRepository;
import com.crm.crm_backend.projects.infrastructure.PmProjectRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.team.api.TeamDtos;
import com.crm.crm_backend.team.application.InvitationAcceptedEvent;
import com.crm.crm_backend.team.application.TeamService;
import com.crm.crm_backend.team.infrastructure.InvitationRepository;

/**
 * Invite someone to a project by email. A person already in the practice is added straight away.
 * Someone new gets the normal practice invite email, and joins the project when they accept it.
 */
@Service
public class ProjectInviteService {

	private static final Logger log = LoggerFactory.getLogger(ProjectInviteService.class);
	private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
	private static final Set<String> ROLES = Set.of(PmAccess.LEAD, PmAccess.EDITOR, PmAccess.MEMBER, PmAccess.VIEWER);

	public record InviteRequest(String email, String fullName, String practiceRole, String projectRole) {
	}

	public record InviteView(UUID id, String email, String role, String invitedByName, Instant createdAt) {
	}

	public record InvitesView(boolean canInviteNew, List<InviteView> invites) {
	}

	/** outcome: ADDED (already in the practice) or INVITED (invite email sent). */
	public record InviteResult(String outcome, String message, List<MemberView> members, InvitesView invites) {
	}

	private final PmProjectInviteRepository invites;
	private final PmProjectMemberRepository members;
	private final PmProjectRepository projects;
	private final UserRepository users;
	private final MembershipRepository memberships;
	private final InvitationRepository practiceInvites;
	private final TeamService team;
	private final ProjectPartsService parts;
	private final PmSupport support;
	private final PmAccess access;
	private final PmAuditLog audit;
	private final PmAlertService alerts;

	public ProjectInviteService(PmProjectInviteRepository invites, PmProjectMemberRepository members, PmProjectRepository projects,
			UserRepository users, MembershipRepository memberships, InvitationRepository practiceInvites, TeamService team,
			ProjectPartsService parts, PmSupport support, PmAccess access, PmAuditLog audit, PmAlertService alerts) {
		this.invites = invites;
		this.members = members;
		this.projects = projects;
		this.users = users;
		this.memberships = memberships;
		this.practiceInvites = practiceInvites;
		this.team = team;
		this.parts = parts;
		this.support = support;
		this.access = access;
		this.audit = audit;
		this.alerts = alerts;
	}

	@Transactional(readOnly = true)
	public InvitesView list(UserPrincipal p, UUID projectId) {
		support.require(p);
		PmProject pr = lead(p, projectId);
		return view(p, pr);
	}

	@Transactional
	public InviteResult invite(UserPrincipal p, UUID projectId, InviteRequest r) {
		support.require(p);
		PmProject pr = lead(p, projectId);
		String email = r == null || r.email() == null ? "" : r.email().trim().toLowerCase(Locale.ROOT);
		if (!EMAIL.matcher(email).matches() || email.length() > 255) {
			throw ApiException.badRequest("Enter a valid email address.");
		}
		String role = r.projectRole() == null || r.projectRole().isBlank() ? PmAccess.MEMBER : r.projectRole().trim().toUpperCase(Locale.ROOT);
		if (!ROLES.contains(role)) {
			throw ApiException.badRequest("Choose a project role.");
		}
		UUID org = p.organizationId();

		User existing = users.findByEmailIgnoreCase(email).orElse(null);
		if (existing != null) {
			if (memberships.findByUserIdAndOrganizationId(existing.getId(), org).isPresent()) {
				if (!support.canUse(org, existing.getId())) {
					throw ApiException.badRequest(email + " is in your practice, but their role can't open Projects. Change their role in Team access first.");
				}
				List<MemberView> list = parts.addMember(p, pr.getId(), new MemberRequest(existing.getId(), role));
				return new InviteResult("ADDED", support.name(existing.getId()) + " is already in your practice, so they were added to the project.",
						list, view(p, pr));
			}
			if (memberships.findByUserId(existing.getId()).isPresent()) {
				throw ApiException.conflict(email + " already belongs to another practice. One login can join one practice for now.");
			}
		}

		if (!RoleGuard.has(p, TeamService.PERM)) {
			throw ApiException.forbidden("Only people who manage team access can invite someone new to the practice. "
					+ "Ask an owner or admin, or add someone who is already in the practice.");
		}
		Instant now = Instant.now();
		boolean openInvite = practiceInvites.findByOrganizationIdAndAcceptedAtIsNullAndCancelledAtIsNullOrderByCreatedAtDesc(org).stream()
				.anyMatch(i -> i.getEmail().equalsIgnoreCase(email) && i.isOpen(now));
		if (!openInvite) {
			String practiceRole = r.practiceRole() == null || r.practiceRole().isBlank() ? "MEMBER" : r.practiceRole().trim();
			team.invite(p, new TeamDtos.InviteRequest(email, r.fullName(), practiceRole, null));
		}

		PmProjectInvite inv = invites.findByProjectIdAndEmailIgnoreCase(pr.getId(), email).orElseGet(PmProjectInvite::new);
		inv.setOrganizationId(org);
		inv.setProjectId(pr.getId());
		inv.setEmail(email);
		inv.setRole(role);
		inv.setInvitedByUserId(p.userId());
		invites.save(inv);
		audit.record(p, "MEMBER_INVITED", pr, null, email + " as " + ProjectPartsService.roleLabel(role)
				+ (openInvite ? " (practice invite already sent)" : ""));
		String msg = openInvite
				? email + " already has a practice invite. They join this project when they accept it."
				: "Invite sent to " + email + ". They join this project when they accept it.";
		return new InviteResult("INVITED", msg, parts.memberViews(pr), view(p, pr));
	}

	@Transactional
	public InvitesView cancel(UserPrincipal p, UUID projectId, UUID inviteId) {
		support.require(p);
		PmProject pr = lead(p, projectId);
		PmProjectInvite inv = invites.findByIdAndProjectId(inviteId, pr.getId())
				.orElseThrow(() -> ApiException.notFound("That invite was not found."));
		invites.delete(inv);
		audit.record(p, "MEMBER_INVITE_CANCELLED", pr, null, inv.getEmail());
		return view(p, pr);
	}

	/** Runs inside the accept transaction. Never throws, so a Projects problem can't block someone joining the practice. */
	@EventListener
	public void onAccepted(InvitationAcceptedEvent e) {
		try {
			for (PmProjectInvite inv : invites.findByOrganizationIdAndEmailIgnoreCase(e.organizationId(), e.email())) {
				PmProject pr = projects.findById(inv.getProjectId()).orElse(null);
				if (pr != null && members.findByProjectIdAndUserId(pr.getId(), e.userId()).isEmpty()) {
					PmProjectMember m = new PmProjectMember();
					m.setOrganizationId(e.organizationId());
					m.setProjectId(pr.getId());
					m.setUserId(e.userId());
					m.setRole(inv.getRole());
					members.save(m);
					audit.record(e.organizationId(), e.userId(), "MEMBER_ADDED", pr, null,
							"Joined from an email invite as " + ProjectPartsService.roleLabel(inv.getRole()));
					alerts.notify(e.organizationId(), List.of(e.userId()), null, new PmAlertService.Alert("PROJECT_MEMBER",
							"You were added to " + pr.getName(), "You joined this project as " + ProjectPartsService.roleLabel(inv.getRole()) + ".",
							"/app/projects/" + pr.getId(), null));
					if (inv.getInvitedByUserId() != null) {
						alerts.notify(e.organizationId(), List.of(inv.getInvitedByUserId()), e.userId(), new PmAlertService.Alert("PROJECT_MEMBER",
								support.name(e.userId()) + " joined " + pr.getName(), "They accepted your invite and are now on the project.",
								"/app/projects/" + pr.getId(), null));
					}
				}
				invites.delete(inv);
			}
		} catch (RuntimeException ex) {
			log.warn("Could not add {} to their invited projects: {}", e.email(), ex.getMessage());
		}
	}

	private PmProject lead(UserPrincipal p, UUID projectId) {
		PmProject pr = access.project(p, projectId);
		access.require(p, pr, PmAccess.LEAD, "Only the project lead or a manager can change who is on this project.");
		return pr;
	}

	private InvitesView view(UserPrincipal p, PmProject pr) {
		List<InviteView> list = invites.findByProjectIdOrderByCreatedAtAsc(pr.getId()).stream()
				.map(i -> new InviteView(i.getId(), i.getEmail(), i.getRole(),
						i.getInvitedByUserId() == null ? null : support.name(i.getInvitedByUserId()), i.getCreatedAt()))
				.toList();
		return new InvitesView(RoleGuard.has(p, TeamService.PERM), list);
	}
}
