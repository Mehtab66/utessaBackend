package com.crm.crm_backend.projects.application;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.projects.api.PmDtos.AuditView;
import com.crm.crm_backend.projects.api.PmDtos.TrashItem;
import com.crm.crm_backend.projects.domain.PmAudit;
import com.crm.crm_backend.projects.domain.PmProject;
import com.crm.crm_backend.projects.domain.PmTask;
import com.crm.crm_backend.projects.infrastructure.PmAuditRepository;
import com.crm.crm_backend.projects.infrastructure.PmProjectRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** The 30-day trash for projects and tasks, and reading the audit trail. */
@Service
public class TrashService {

	public static final int KEEP_DAYS = 30;

	private final PmProjectRepository projects;
	private final PmTaskRepository tasks;
	private final PmAuditRepository auditRows;
	private final PmSupport support;
	private final PmAccess access;
	private final PmAuditLog audit;

	public TrashService(PmProjectRepository projects, PmTaskRepository tasks, PmAuditRepository auditRows, PmSupport support,
			PmAccess access, PmAuditLog audit) {
		this.projects = projects;
		this.tasks = tasks;
		this.auditRows = auditRows;
		this.support = support;
		this.access = access;
		this.audit = audit;
	}

	/* ── Trash ──────────────────────────────────────────────────────── */

	/** What this person can see in the trash: projects they could see, and tasks of projects they can see. */
	@Transactional(readOnly = true)
	public List<TrashItem> list(UserPrincipal p) {
		support.require(p);
		UUID org = p.organizationId();
		List<PmProject> trashedProjects = projects.findTrashed(org);
		List<PmTask> trashedTasks = tasks.findTrashed(org);
		Set<UUID> projectIds = new HashSet<>();
		trashedTasks.forEach(t -> projectIds.add(t.getProjectId()));
		Map<UUID, PmProject> taskProjects = projectIds.isEmpty() ? Map.of()
				: projects.findAnyByIds(new ArrayList<>(projectIds)).stream().collect(Collectors.toMap(PmProject::getId, Function.identity()));
		Set<UUID> people = new HashSet<>();
		trashedProjects.forEach(x -> people.add(x.getDeletedByUserId()));
		trashedTasks.forEach(x -> people.add(x.getDeletedByUserId()));
		Map<UUID, String> names = support.names(people);
		List<TrashItem> out = new ArrayList<>();
		for (PmProject pr : trashedProjects) {
			String role = access.role(p, pr);
			if (role == null) {
				continue;
			}
			out.add(new TrashItem("PROJECT", pr.getId(), pr.getName(), null, names.get(pr.getDeletedByUserId()), pr.getDeletedAt(),
					purgeOn(pr.getDeletedAt()), PmAccess.atLeast(role, PmAccess.LEAD)));
		}
		for (PmTask t : trashedTasks) {
			PmProject pr = taskProjects.get(t.getProjectId());
			if (pr == null || pr.getDeletedAt() != null) {
				continue;
			}
			String role = access.role(p, pr);
			if (role == null) {
				continue;
			}
			out.add(new TrashItem("TASK", t.getId(), t.getTitle(), pr.getName(), names.get(t.getDeletedByUserId()), t.getDeletedAt(),
					purgeOn(t.getDeletedAt()), canRestoreTask(p, role, t)));
		}
		out.sort(Comparator.comparing(TrashItem::deletedAt, Comparator.nullsLast(Comparator.reverseOrder())));
		return out;
	}

	@Transactional
	public void restoreProject(UserPrincipal p, UUID id) {
		support.require(p);
		PmProject pr = projects.findTrashedById(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("That project isn't in the trash any more."));
		String role = access.role(p, pr);
		if (role == null) {
			throw ApiException.notFound("That project isn't in the trash any more.");
		}
		if (!PmAccess.atLeast(role, PmAccess.LEAD)) {
			throw ApiException.forbidden("Only the project lead or a manager can bring this project back.");
		}
		audit.record(p, "PROJECT_RESTORED", pr, null, "Brought back from the trash");
		projects.restore(pr.getId());
		tasks.restoreProjectTasks(pr.getId());
	}

	@Transactional
	public void restoreTask(UserPrincipal p, UUID id) {
		support.require(p);
		PmTask t = tasks.findTrashedById(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("That task isn't in the trash any more."));
		PmProject pr = projects.findByIdAndOrganizationId(t.getProjectId(), p.organizationId())
				.orElseThrow(() -> ApiException.badRequest("Bring back its project first."));
		String role = access.role(p, pr);
		if (role == null) {
			throw ApiException.notFound("That task isn't in the trash any more.");
		}
		if (!canRestoreTask(p, role, t)) {
			throw ApiException.forbidden("Only the person who added this task, an editor or the project lead can bring it back.");
		}
		if (t.getParentId() != null && tasks.findByIdAndOrganizationId(t.getParentId(), p.organizationId()).isEmpty()) {
			throw ApiException.badRequest("Bring back its main task first.");
		}
		audit.record(p, "TASK_RESTORED", pr, t, "Brought back from the trash");
		tasks.restoreWithChildren(t.getId());
	}

	/** Removes an item for good. Practice owner only; the audit trail keeps a record. */
	@Transactional
	public void purge(UserPrincipal p, String type, UUID id) {
		requireOwner(p);
		UUID org = p.organizationId();
		if ("PROJECT".equalsIgnoreCase(type)) {
			PmProject pr = projects.findTrashedById(id, org).orElseThrow(() -> ApiException.notFound("That project isn't in the trash any more."));
			audit.record(p, "PROJECT_PURGED", pr, null, "Deleted for good");
			projects.purge(pr.getId());
		} else {
			PmTask t = tasks.findTrashedById(id, org).orElseThrow(() -> ApiException.notFound("That task isn't in the trash any more."));
			audit.record(p, "TASK_PURGED", null, t, "Deleted for good");
			tasks.purge(t.getId());
		}
	}

	/** Empties the whole trash for good. Practice owner only. */
	@Transactional
	public int empty(UserPrincipal p) {
		requireOwner(p);
		UUID org = p.organizationId();
		int n = 0;
		for (PmTask t : tasks.findTrashed(org)) {
			audit.record(p, "TASK_PURGED", null, t, "Deleted for good (emptied the trash)");
			n += tasks.purge(t.getId());
		}
		for (PmProject pr : projects.findTrashed(org)) {
			audit.record(p, "PROJECT_PURGED", pr, null, "Deleted for good (emptied the trash)");
			n += projects.purge(pr.getId());
		}
		return n;
	}

	/** Called by the nightly job: removes items that have been in the trash for 30 days. */
	@Transactional
	public int purgeExpired() {
		Instant cutoff = Instant.now().minus(KEEP_DAYS, ChronoUnit.DAYS);
		return tasks.purgeOlderThan(cutoff) + projects.purgeOlderThan(cutoff);
	}

	private static void requireOwner(UserPrincipal p) {
		if (!PmSupport.isPracticeOwner(p)) {
			throw ApiException.forbidden("Only the practice owner can delete items for good. Items leave the trash on their own after "
					+ KEEP_DAYS + " days.");
		}
	}

	private static boolean canRestoreTask(UserPrincipal p, String role, PmTask t) {
		return PmAccess.atLeast(role, PmAccess.EDITOR) || (PmAccess.atLeast(role, PmAccess.MEMBER)
				&& (p.userId().equals(t.getCreatedByUserId()) || p.userId().equals(t.getDeletedByUserId())));
	}

	private static LocalDate purgeOn(Instant deletedAt) {
		return deletedAt == null ? null : LocalDate.ofInstant(deletedAt.plus(KEEP_DAYS, ChronoUnit.DAYS), java.time.ZoneOffset.UTC);
	}

	/* ── Audit trail ────────────────────────────────────────────────── */

	/**
	 * The latest 300 audit rows: for one task or project (its lead), or the whole practice (managers). Task
	 * and project rows stay readable after they are deleted, for the people who could open the whole log.
	 */
	@Transactional(readOnly = true)
	public List<AuditView> audit(UserPrincipal p, UUID projectId, UUID taskId) {
		support.require(p);
		UUID org = p.organizationId();
		List<PmAudit> rows;
		if (taskId != null || projectId != null) {
			UUID pid = projectId;
			if (taskId != null) {
				pid = tasks.findByIdAndOrganizationId(taskId, org).map(PmTask::getProjectId).orElse(null);
			}
			PmProject pr = pid == null ? null : projects.findByIdAndOrganizationId(pid, org).orElse(null);
			if (pr == null) {
				support.requireAdmin(p);
			} else {
				access.require(p, pr, PmAccess.LEAD, "Only the project lead or a manager can read the audit trail.");
			}
			rows = taskId != null ? auditRows.findTop300ByOrganizationIdAndTaskIdOrderByCreatedAtDesc(org, taskId)
					: auditRows.findTop300ByOrganizationIdAndProjectIdOrderByCreatedAtDesc(org, projectId);
		} else {
			support.requireAdmin(p);
			rows = auditRows.findTop300ByOrganizationIdOrderByCreatedAtDesc(org);
		}
		return rows.stream().map(a -> new AuditView(a.getId(), a.getUserName(), a.getAction(), a.getProjectId(), a.getProjectName(),
				a.getTaskId(), a.getTaskTitle(), a.isPatientLinked(), a.getDetails(), a.getCreatedAt())).toList();
	}
}
