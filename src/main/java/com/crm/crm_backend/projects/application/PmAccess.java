package com.crm.crm_backend.projects.application;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.crm.crm_backend.projects.domain.PmProject;
import com.crm.crm_backend.projects.domain.PmProjectMember;
import com.crm.crm_backend.projects.infrastructure.PmProjectMemberRepository;
import com.crm.crm_backend.projects.infrastructure.PmProjectRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Who may do what in a project.
 * <ul>
 * <li>Open project: everyone with Projects. Managers (pmadmin) and the owner act as Lead; members have their role;
 * everyone else acts as Member.</li>
 * <li>Private project: only its members, its owner and the practice owner.</li>
 * </ul>
 * Viewer: read and comment. Member: add and work on tasks. Editor: also delete any task and manage milestones.
 * Lead: also change the project, its people, archive and delete it.
 */
@Component
public class PmAccess {

	public static final String LEAD = "LEAD";
	public static final String EDITOR = "EDITOR";
	public static final String MEMBER = "MEMBER";
	public static final String VIEWER = "VIEWER";
	public static final List<String> ROLES = List.of(LEAD, EDITOR, MEMBER, VIEWER);

	private final PmProjectMemberRepository members;
	private final PmProjectRepository projects;
	private final PmSupport support;

	public PmAccess(PmProjectMemberRepository members, PmProjectRepository projects, PmSupport support) {
		this.members = members;
		this.projects = projects;
		this.support = support;
	}

	public static int rank(String role) {
		if (role == null) {
			return 0;
		}
		return switch (role) {
			case LEAD -> 4;
			case EDITOR -> 3;
			case MEMBER -> 2;
			case VIEWER -> 1;
			default -> 0;
		};
	}

	public static boolean atLeast(String role, String needed) {
		return rank(role) >= rank(needed);
	}

	/** This person's role in the project, or null when they can't see it. */
	public String role(UserPrincipal p, PmProject pr) {
		String member = members.findByProjectIdAndUserId(pr.getId(), p.userId()).map(PmProjectMember::getRole).orElse(null);
		return roleOf(p, pr, member, support.isAdmin(p));
	}

	/** Roles for many projects at once (lists). Projects the person can't see are left out. */
	public Map<UUID, String> roles(UserPrincipal p, Collection<PmProject> list) {
		Map<UUID, String> mine = members.findByOrganizationIdAndUserId(p.organizationId(), p.userId()).stream()
				.collect(Collectors.toMap(PmProjectMember::getProjectId, PmProjectMember::getRole, (a, b) -> a));
		boolean admin = support.isAdmin(p);
		Map<UUID, String> out = new HashMap<>();
		for (PmProject pr : list) {
			String r = roleOf(p, pr, mine.get(pr.getId()), admin);
			if (r != null) {
				out.put(pr.getId(), r);
			}
		}
		return out;
	}

	static String roleOf(UserPrincipal p, PmProject pr, String memberRole, boolean admin) {
		if (p.userId().equals(pr.getOwnerUserId())) {
			return LEAD;
		}
		if (pr.isPrivate()) {
			if (memberRole != null) {
				return memberRole;
			}
			return PmSupport.isPracticeOwner(p) ? LEAD : null;
		}
		if (admin) {
			return LEAD;
		}
		return memberRole != null ? memberRole : MEMBER;
	}

	/** The project, if this person can see it; otherwise "not found" (private projects stay hidden). */
	public PmProject project(UserPrincipal p, UUID id) {
		PmProject pr = projects.findByIdAndOrganizationId(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Project not found. It may have been deleted."));
		if (role(p, pr) == null) {
			throw ApiException.notFound("Project not found. It may have been deleted.");
		}
		return pr;
	}

	/** Throws unless this person's role in the project is at least the one needed. Returns their role. */
	public String require(UserPrincipal p, PmProject pr, String needed, String message) {
		String r = role(p, pr);
		if (r == null) {
			throw ApiException.notFound("Project not found. It may have been deleted.");
		}
		if (!atLeast(r, needed)) {
			throw ApiException.forbidden(message);
		}
		return r;
	}

	/** Can this practice member see the project (used before giving them a task or an alert)? */
	public boolean canSee(UUID userId, PmProject pr) {
		if (!pr.isPrivate()) {
			return true;
		}
		return userId.equals(pr.getOwnerUserId()) || members.findByProjectIdAndUserId(pr.getId(), userId).isPresent();
	}

	/** Adds someone to a private project as a Member (so a task given to them stays visible to them). */
	public boolean ensureMember(PmProject pr, UUID userId) {
		if (userId == null || canSee(userId, pr)) {
			return false;
		}
		PmProjectMember m = new PmProjectMember();
		m.setOrganizationId(pr.getOrganizationId());
		m.setProjectId(pr.getId());
		m.setUserId(userId);
		m.setRole(MEMBER);
		members.save(m);
		return true;
	}

	/** The project's leads (owner and Lead members): who STAT tasks go to. */
	public List<UUID> leads(PmProject pr) {
		List<UUID> out = new java.util.ArrayList<>(members.findByProjectId(pr.getId()).stream()
				.filter(m -> LEAD.equals(m.getRole())).map(PmProjectMember::getUserId).toList());
		if (pr.getOwnerUserId() != null && !out.contains(pr.getOwnerUserId())) {
			out.add(pr.getOwnerUserId());
		}
		return out;
	}
}
