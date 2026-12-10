package com.crm.crm_backend.projects.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.projects.api.PmDtos.MemberRequest;
import com.crm.crm_backend.projects.api.PmDtos.MemberView;
import com.crm.crm_backend.projects.api.PmDtos.MilestoneRequest;
import com.crm.crm_backend.projects.api.PmDtos.MilestoneView;
import com.crm.crm_backend.projects.api.PmDtos.Person;
import com.crm.crm_backend.projects.domain.PmActivity;
import com.crm.crm_backend.projects.domain.PmMilestone;
import com.crm.crm_backend.projects.domain.PmProject;
import com.crm.crm_backend.projects.domain.PmProjectMember;
import com.crm.crm_backend.projects.domain.PmTask;
import com.crm.crm_backend.projects.infrastructure.PmActivityRepository;
import com.crm.crm_backend.projects.infrastructure.PmMilestoneRepository;
import com.crm.crm_backend.projects.infrastructure.PmProjectMemberRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** A project's people (with their project role) and its milestones. */
@Service
public class ProjectPartsService {

	private static final int MAX_MILESTONES = 50;
	private static final int MAX_MEMBERS = 200;

	private final PmProjectMemberRepository members;
	private final PmMilestoneRepository milestones;
	private final PmTaskRepository tasks;
	private final PmActivityRepository activity;
	private final PmSupport support;
	private final PmAccess access;
	private final PmAuditLog audit;
	private final PmAlertService alerts;

	public ProjectPartsService(PmProjectMemberRepository members, PmMilestoneRepository milestones, PmTaskRepository tasks,
			PmActivityRepository activity, PmSupport support, PmAccess access, PmAuditLog audit, PmAlertService alerts) {
		this.members = members;
		this.milestones = milestones;
		this.tasks = tasks;
		this.activity = activity;
		this.support = support;
		this.access = access;
		this.audit = audit;
		this.alerts = alerts;
	}

	/* ── Members ────────────────────────────────────────────────────── */

	/** The project's people: the owner first, then leads, editors, members and viewers. */
	public List<MemberView> memberViews(PmProject pr) {
		List<PmProjectMember> rows = members.findByProjectId(pr.getId());
		Map<UUID, Person> team = support.people(pr.getOrganizationId()).stream()
				.collect(Collectors.toMap(Person::userId, Function.identity(), (a, b) -> a));
		List<UUID> ids = new ArrayList<>(rows.stream().map(PmProjectMember::getUserId).toList());
		if (pr.getOwnerUserId() != null && !ids.contains(pr.getOwnerUserId())) {
			ids.add(pr.getOwnerUserId());
		}
		Map<UUID, String> names = support.names(ids);
		Map<UUID, String> roleOf = rows.stream().collect(Collectors.toMap(PmProjectMember::getUserId, PmProjectMember::getRole, (a, b) -> a));
		List<MemberView> out = new ArrayList<>();
		for (UUID id : ids) {
			boolean owner = id.equals(pr.getOwnerUserId());
			Person person = team.get(id);
			out.add(new MemberView(id, names.getOrDefault(id, "Former member"), person == null ? "No Projects access" : person.roleName(),
					owner ? PmAccess.LEAD : roleOf.getOrDefault(id, PmAccess.MEMBER), owner));
		}
		out.sort(Comparator.comparing((MemberView m) -> !m.owner()).thenComparing(m -> -PmAccess.rank(m.role()))
				.thenComparing(MemberView::name, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
		return out;
	}

	@Transactional
	public List<MemberView> addMember(UserPrincipal p, UUID projectId, MemberRequest r) {
		support.require(p);
		PmProject pr = access.project(p, projectId);
		access.require(p, pr, PmAccess.LEAD, "Only the project lead or a manager can change who is on this project.");
		if (r == null || r.userId() == null) {
			throw ApiException.badRequest("Pick a person to add.");
		}
		support.requireAssignable(p.organizationId(), r.userId());
		String role = role(r.role());
		PmProjectMember m = members.findByProjectIdAndUserId(pr.getId(), r.userId()).orElse(null);
		if (m != null) {
			return changeRole(p, pr, m, role);
		}
		if (members.findByProjectId(pr.getId()).size() >= MAX_MEMBERS) {
			throw ApiException.badRequest("A project can have up to " + MAX_MEMBERS + " people.");
		}
		m = new PmProjectMember();
		m.setOrganizationId(pr.getOrganizationId());
		m.setProjectId(pr.getId());
		m.setUserId(r.userId());
		m.setRole(r.userId().equals(pr.getOwnerUserId()) ? PmAccess.LEAD : role);
		members.save(m);
		String who = support.name(r.userId());
		log(p, pr, "added " + who + " as " + roleLabel(m.getRole()));
		audit.record(p, "MEMBER_ADDED", pr, null, who + " as " + roleLabel(m.getRole()));
		alerts.notify(p.organizationId(), List.of(r.userId()), p.userId(), new PmAlertService.Alert("PROJECT_MEMBER",
				"You were added to " + pr.getName(), support.name(p.userId()) + " added you to this project as " + roleLabel(m.getRole()) + ".",
				"/app/projects/" + pr.getId(), null));
		return memberViews(pr);
	}

	@Transactional
	public List<MemberView> updateMember(UserPrincipal p, UUID projectId, UUID userId, MemberRequest r) {
		support.require(p);
		PmProject pr = access.project(p, projectId);
		access.require(p, pr, PmAccess.LEAD, "Only the project lead or a manager can change who is on this project.");
		PmProjectMember m = members.findByProjectIdAndUserId(pr.getId(), userId)
				.orElseThrow(() -> ApiException.notFound("That person isn't on this project."));
		return changeRole(p, pr, m, role(r == null ? null : r.role()));
	}

	private List<MemberView> changeRole(UserPrincipal p, PmProject pr, PmProjectMember m, String role) {
		if (m.getUserId().equals(pr.getOwnerUserId()) && !PmAccess.LEAD.equals(role)) {
			throw ApiException.badRequest("The project owner is always a lead. Choose a new owner first.");
		}
		if (role.equals(m.getRole())) {
			return memberViews(pr);
		}
		String before = m.getRole();
		m.setRole(role);
		members.save(m);
		String who = support.name(m.getUserId());
		log(p, pr, "made " + who + " " + roleLabel(role));
		audit.record(p, "MEMBER_CHANGED", pr, null, who + ": " + roleLabel(before) + " to " + roleLabel(role));
		return memberViews(pr);
	}

	@Transactional
	public List<MemberView> removeMember(UserPrincipal p, UUID projectId, UUID userId) {
		support.require(p);
		PmProject pr = access.project(p, projectId);
		access.require(p, pr, PmAccess.LEAD, "Only the project lead or a manager can change who is on this project.");
		if (userId.equals(pr.getOwnerUserId())) {
			throw ApiException.badRequest("The project owner can't be removed. Choose a new owner first.");
		}
		PmProjectMember m = members.findByProjectIdAndUserId(pr.getId(), userId)
				.orElseThrow(() -> ApiException.notFound("That person isn't on this project."));
		members.delete(m);
		String who = support.name(userId);
		log(p, pr, "removed " + who + " from this project");
		audit.record(p, "MEMBER_REMOVED", pr, null, who);
		return memberViews(pr);
	}

	private static String role(String value) {
		String r = value == null || value.isBlank() ? PmAccess.MEMBER : value.trim().toUpperCase(Locale.ROOT);
		if (!PmAccess.ROLES.contains(r)) {
			throw ApiException.badRequest("A project role is lead, editor, member or viewer.");
		}
		return r;
	}

	static String roleLabel(String role) {
		return switch (role) {
			case PmAccess.LEAD -> "project lead";
			case PmAccess.EDITOR -> "editor";
			case PmAccess.VIEWER -> "viewer";
			default -> "member";
		};
	}

	/* ── Milestones ─────────────────────────────────────────────────── */

	public List<MilestoneView> milestoneViews(List<PmMilestone> list, List<PmTask> projectTasks, LocalDate today) {
		Map<UUID, List<PmTask>> byMilestone = projectTasks.stream().filter(t -> t.getMilestoneId() != null)
				.collect(Collectors.groupingBy(PmTask::getMilestoneId));
		return list.stream().sorted(Comparator.comparingInt(PmMilestone::getPosition)).map(m -> {
			List<PmTask> ts = byMilestone.getOrDefault(m.getId(), List.of());
			long done = ts.stream().filter(t -> t.getCompletedAt() != null).count();
			boolean isDone = m.getDoneAt() != null;
			boolean missed = !isDone && m.getDueDate() != null && m.getDueDate().isBefore(today);
			return new MilestoneView(m.getId(), m.getName(), m.getDescription(), m.getDueDate(), isDone, m.getDoneAt(), m.getPosition(),
					ts.size(), done, missed);
		}).toList();
	}

	private List<MilestoneView> milestonesOf(PmProject pr) {
		return milestoneViews(milestones.findByProjectIdOrderByPositionAsc(pr.getId()), tasks.findByProjectIdOrderByPositionAsc(pr.getId()),
				support.today(pr.getOrganizationId()));
	}

	@Transactional
	public List<MilestoneView> addMilestone(UserPrincipal p, UUID projectId, MilestoneRequest r) {
		support.require(p);
		PmProject pr = access.project(p, projectId);
		access.require(p, pr, PmAccess.EDITOR, "Only editors and the project lead can add milestones.");
		TaskService.requireNotArchived(pr);
		if (milestones.findByProjectIdOrderByPositionAsc(pr.getId()).size() >= MAX_MILESTONES) {
			throw ApiException.badRequest("A project can have up to " + MAX_MILESTONES + " milestones.");
		}
		PmMilestone m = new PmMilestone();
		m.setOrganizationId(pr.getOrganizationId());
		m.setProjectId(pr.getId());
		m.setName(PmSupport.required(r == null ? null : r.name(), 200, "A milestone name"));
		m.setDescription(PmSupport.clean(r.description(), 5000));
		m.setDueDate(r.dueDate());
		m.setDoneAt(Boolean.TRUE.equals(r.done()) ? Instant.now() : null);
		m.setPosition(milestones.maxPosition(pr.getId()) + 1);
		milestones.save(m);
		log(p, pr, "added the milestone \"" + m.getName() + "\"");
		return milestonesOf(pr);
	}

	@Transactional
	public List<MilestoneView> updateMilestone(UserPrincipal p, UUID id, MilestoneRequest r) {
		support.require(p);
		PmMilestone m = milestones.findByIdAndOrganizationId(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Milestone not found. It may have been deleted."));
		PmProject pr = access.project(p, m.getProjectId());
		access.require(p, pr, PmAccess.EDITOR, "Only editors and the project lead can change milestones.");
		TaskService.requireNotArchived(pr);
		if (r.name() != null) {
			m.setName(PmSupport.required(r.name(), 200, "A milestone name"));
			m.setDescription(PmSupport.clean(r.description(), 5000));
			m.setDueDate(r.dueDate());
		}
		if (r.done() != null && r.done() != (m.getDoneAt() != null)) {
			m.setDoneAt(r.done() ? Instant.now() : null);
			log(p, pr, (r.done() ? "marked the milestone \"" : "reopened the milestone \"") + m.getName() + "\"");
		}
		milestones.save(m);
		return milestonesOf(pr);
	}

	/** Removes a milestone. Its tasks stay in the project. */
	@Transactional
	public List<MilestoneView> deleteMilestone(UserPrincipal p, UUID id) {
		support.require(p);
		PmMilestone m = milestones.findByIdAndOrganizationId(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Milestone not found. It may have been deleted."));
		PmProject pr = access.project(p, m.getProjectId());
		access.require(p, pr, PmAccess.EDITOR, "Only editors and the project lead can remove milestones.");
		for (PmTask t : tasks.findByMilestoneId(m.getId())) {
			t.setMilestoneId(null);
			tasks.save(t);
		}
		milestones.delete(m);
		log(p, pr, "removed the milestone \"" + m.getName() + "\"");
		return milestonesOf(pr);
	}

	private void log(UserPrincipal p, PmProject pr, String text) {
		PmActivity a = new PmActivity();
		a.setOrganizationId(pr.getOrganizationId());
		a.setProjectId(pr.getId());
		a.setUserId(p.userId());
		a.setText(PmSupport.clean(text, 500));
		activity.save(a);
	}
}
