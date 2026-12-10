package com.crm.crm_backend.projects.application;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.organization.application.PracticeRoles;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.projects.api.PmDtos.QueueRequest;
import com.crm.crm_backend.projects.api.PmDtos.QueueView;
import com.crm.crm_backend.projects.api.PmDtos.TaskDetail;
import com.crm.crm_backend.projects.domain.PmProject;
import com.crm.crm_backend.projects.domain.PmQueue;
import com.crm.crm_backend.projects.domain.PmQueueMember;
import com.crm.crm_backend.projects.domain.PmTask;
import com.crm.crm_backend.projects.domain.PmTaskPerson;
import com.crm.crm_backend.projects.infrastructure.PmQueueMemberRepository;
import com.crm.crm_backend.projects.infrastructure.PmQueueRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskPersonRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** Role queues: work waiting for a practice role (or listed people) to claim. */
@Service
public class QueueService {

	private final PmQueueRepository queues;
	private final PmQueueMemberRepository members;
	private final PmTaskRepository tasks;
	private final PmTaskPersonRepository people;
	private final MembershipRepository memberships;
	private final PmSupport support;
	private final PmAccess access;
	private final TaskService taskService;
	private final PmAuditLog audit;
	private final PmAlertService alerts;

	public QueueService(PmQueueRepository queues, PmQueueMemberRepository members, PmTaskRepository tasks,
			PmTaskPersonRepository people, MembershipRepository memberships, PmSupport support, PmAccess access,
			@Lazy TaskService taskService, PmAuditLog audit, PmAlertService alerts) {
		this.queues = queues;
		this.members = members;
		this.tasks = tasks;
		this.people = people;
		this.memberships = memberships;
		this.support = support;
		this.access = access;
		this.taskService = taskService;
		this.audit = audit;
		this.alerts = alerts;
	}

	@Transactional(readOnly = true)
	public List<QueueView> list(UserPrincipal p) {
		support.require(p);
		UUID org = p.organizationId();
		List<PmQueue> list = queues.findByOrganizationIdOrderByPositionAsc(org);
		Map<UUID, Long> open = tasks.findOpenInQueues(org).stream()
				.filter(t -> t.getQueueId() != null)
				.collect(Collectors.groupingBy(PmTask::getQueueId, Collectors.counting()));
		Map<UUID, List<UUID>> memberMap = members.findByQueueIdIn(list.stream().map(PmQueue::getId).toList()).stream()
				.collect(Collectors.groupingBy(PmQueueMember::getQueueId, Collectors.mapping(PmQueueMember::getUserId, Collectors.toList())));
		return list.stream().map(q -> new QueueView(q.getId(), q.getName(), q.getRoleKey(), q.getDescription(), q.isActive(),
				q.getPosition(), memberMap.getOrDefault(q.getId(), List.of()), open.getOrDefault(q.getId(), 0L))).toList();
	}

	@Transactional
	public QueueView create(UserPrincipal p, QueueRequest r) {
		support.requireAdmin(p);
		UUID org = p.organizationId();
		String name = PmSupport.required(r.name(), 80, "A queue name");
		if (queues.existsByOrganizationIdAndNameIgnoreCase(org, name)) {
			throw ApiException.conflict("A queue with that name already exists.");
		}
		PmQueue q = new PmQueue();
		q.setOrganizationId(org);
		q.setName(name);
		q.setRoleKey(cleanRole(r.roleKey()));
		q.setDescription(PmSupport.clean(r.description(), 2000));
		q.setActive(r.active() == null || r.active());
		q.setPosition(queues.findByOrganizationIdOrderByPositionAsc(org).size());
		queues.save(q);
		replaceMembers(org, q.getId(), r.memberIds());
		audit.record(p, "QUEUE_CREATED", null, null, q.getName());
		return list(p).stream().filter(x -> x.id().equals(q.getId())).findFirst().orElseThrow();
	}

	@Transactional
	public QueueView update(UserPrincipal p, UUID id, QueueRequest r) {
		support.requireAdmin(p);
		UUID org = p.organizationId();
		PmQueue q = queues.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Queue not found."));
		if (r.name() != null) {
			String name = PmSupport.required(r.name(), 80, "A queue name");
			if (!name.equalsIgnoreCase(q.getName()) && queues.existsByOrganizationIdAndNameIgnoreCase(org, name)) {
				throw ApiException.conflict("A queue with that name already exists.");
			}
			q.setName(name);
		}
		if (r.roleKey() != null || (r.roleKey() == null && r.name() != null)) {
			q.setRoleKey(cleanRole(r.roleKey()));
		}
		if (r.description() != null) {
			q.setDescription(PmSupport.clean(r.description(), 2000));
		}
		if (r.active() != null) {
			q.setActive(r.active());
		}
		queues.save(q);
		if (r.memberIds() != null) {
			replaceMembers(org, q.getId(), r.memberIds());
		}
		return list(p).stream().filter(x -> x.id().equals(q.getId())).findFirst().orElseThrow();
	}

	@Transactional
	public void delete(UserPrincipal p, UUID id) {
		support.requireAdmin(p);
		PmQueue q = queues.findByIdAndOrganizationId(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Queue not found."));
		for (PmTask t : tasks.findByQueueId(q.getId())) {
			t.setQueueId(null);
			tasks.save(t);
		}
		members.deleteByQueueId(q.getId());
		queues.delete(q);
		audit.record(p, "QUEUE_DELETED", null, null, q.getName());
	}

	/** Open tasks in queues this person can claim. */
	@Transactional(readOnly = true)
	public List<com.crm.crm_backend.projects.api.PmDtos.TaskView> myQueueTasks(UserPrincipal p) {
		support.require(p);
		UUID org = p.organizationId();
		Set<UUID> mine = queuesICanClaim(p);
		if (mine.isEmpty()) {
			return List.of();
		}
		List<PmTask> open = tasks.findOpenInQueues(org).stream()
				.filter(t -> t.getQueueId() != null && mine.contains(t.getQueueId()))
				.toList();
		return taskService.views(p, open);
	}

	@Transactional
	public TaskDetail claim(UserPrincipal p, UUID taskId) {
		support.require(p);
		UUID org = p.organizationId();
		PmTask t = tasks.findByIdAndOrganizationId(taskId, org).orElseThrow(() -> ApiException.notFound("Task not found."));
		if (t.getQueueId() == null) {
			throw ApiException.badRequest("This task isn't waiting in a queue.");
		}
		PmQueue q = queues.findByIdAndOrganizationId(t.getQueueId(), org)
				.orElseThrow(() -> ApiException.badRequest("That queue isn't available any more."));
		if (!canClaim(p, q)) {
			throw ApiException.forbidden("Your role can't claim from the " + q.getName() + " queue.");
		}
		PmProject project = access.project(p, t.getProjectId());
		access.require(p, project, PmAccess.MEMBER, "Viewers can read, but can't claim tasks.");
		if (project.isArchived()) {
			throw ApiException.badRequest("This project is archived.");
		}
		t.setQueueId(null);
		tasks.save(t);
		List<UUID> assignees = people.findByTaskId(t.getId()).stream()
				.filter(x -> PmTaskPerson.ASSIGNEE.equals(x.getKind()))
				.map(PmTaskPerson::getUserId).collect(Collectors.toCollection(ArrayList::new));
		if (!assignees.contains(p.userId())) {
			PmTaskPerson row = new PmTaskPerson();
			row.setOrganizationId(org);
			row.setTaskId(t.getId());
			row.setUserId(p.userId());
			row.setKind(PmTaskPerson.ASSIGNEE);
			people.save(row);
			access.ensureMember(project, p.userId());
		}
		audit.record(p, "TASK_CLAIMED", project, t, "Claimed from " + q.getName());
		alerts.notify(org, List.of(project.getOwnerUserId()), p.userId(),
				PmAlertService.safeAlert("CLAIMED", "Claimed: " + t.getTitle(),
						support.name(p.userId()) + " claimed this from the " + q.getName() + " queue.", TaskService.link(t), null, t));
		return taskService.detail(p, t.getId());
	}

	public PmQueue require(UUID org, UUID id) {
		if (id == null) {
			return null;
		}
		return queues.findByIdAndOrganizationId(id, org)
				.orElseThrow(() -> ApiException.badRequest("That queue isn't available any more."));
	}

	public Set<UUID> queuesICanClaim(UserPrincipal p) {
		UUID org = p.organizationId();
		String roleKey = roleKeyOf(p);
		Set<UUID> out = new LinkedHashSet<>();
		for (PmQueue q : queues.findByOrganizationIdOrderByPositionAsc(org)) {
			if (q.isActive() && canClaim(p, q, roleKey)) {
				out.add(q.getId());
			}
		}
		return out;
	}

	public boolean canClaim(UserPrincipal p, PmQueue q) {
		return canClaim(p, q, roleKeyOf(p));
	}

	private String roleKeyOf(UserPrincipal p) {
		return memberships.findByUserIdAndOrganizationId(p.userId(), p.organizationId())
				.map(m -> PracticeRoles.keyOf(m.getRole(), m.getCustomRoleId()))
				.orElse(p.role() == null ? "MEMBER" : p.role());
	}

	private boolean canClaim(UserPrincipal p, PmQueue q, String roleKey) {
		if (!q.isActive()) {
			return false;
		}
		if (support.isAdmin(p) || PmSupport.isPracticeOwner(p)) {
			return true;
		}
		if (q.getRoleKey() != null && q.getRoleKey().equalsIgnoreCase(roleKey)) {
			return true;
		}
		return members.existsByQueueIdAndUserId(q.getId(), p.userId());
	}

	/** Users who hold a practice role key (built-in or custom). */
	public List<UUID> usersWithRole(UUID org, String roleKey) {
		if (roleKey == null || roleKey.isBlank()) {
			return List.of();
		}
		String key = roleKey.trim().toUpperCase(Locale.ROOT);
		List<UUID> out = new ArrayList<>();
		for (Membership m : memberships.findByOrganizationId(org)) {
			if (key.equalsIgnoreCase(PracticeRoles.keyOf(m.getRole(), m.getCustomRoleId()))) {
				out.add(m.getUserId());
			}
		}
		return out;
	}

	private void replaceMembers(UUID org, UUID queueId, List<UUID> ids) {
		members.deleteByQueueId(queueId);
		if (ids == null) {
			return;
		}
		for (UUID u : ids.stream().filter(Objects::nonNull).distinct().toList()) {
			support.requireAssignable(org, u);
			PmQueueMember m = new PmQueueMember();
			m.setOrganizationId(org);
			m.setQueueId(queueId);
			m.setUserId(u);
			members.save(m);
		}
	}

	private static String cleanRole(String roleKey) {
		if (roleKey == null || roleKey.isBlank()) {
			return null;
		}
		return roleKey.trim().toUpperCase(Locale.ROOT);
	}
}
