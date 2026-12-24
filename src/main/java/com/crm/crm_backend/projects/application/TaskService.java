package com.crm.crm_backend.projects.application;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.projects.infrastructure.PmQueueRepository;

import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.projects.api.PmDtos.ActivityView;
import com.crm.crm_backend.projects.api.PmDtos.AttachmentView;
import com.crm.crm_backend.projects.api.PmDtos.BulkRequest;
import com.crm.crm_backend.projects.api.PmDtos.BulkResult;
import com.crm.crm_backend.projects.api.PmDtos.CheckRequest;
import com.crm.crm_backend.projects.api.PmDtos.CheckView;
import com.crm.crm_backend.projects.api.PmDtos.CommentRequest;
import com.crm.crm_backend.projects.api.PmDtos.CommentView;
import com.crm.crm_backend.projects.api.PmDtos.LinkView;
import com.crm.crm_backend.projects.api.PmDtos.MoveRequest;
import com.crm.crm_backend.projects.api.PmDtos.Ref;
import com.crm.crm_backend.projects.api.PmDtos.Summary;
import com.crm.crm_backend.projects.api.PmDtos.TaskDetail;
import com.crm.crm_backend.projects.api.PmDtos.TaskRequest;
import com.crm.crm_backend.projects.api.PmDtos.TaskView;
import com.crm.crm_backend.projects.domain.PmActivity;
import com.crm.crm_backend.projects.domain.PmAttachment;
import com.crm.crm_backend.projects.domain.PmCheck;
import com.crm.crm_backend.projects.domain.PmComment;
import com.crm.crm_backend.projects.domain.PmMilestone;
import com.crm.crm_backend.projects.domain.PmProject;
import com.crm.crm_backend.projects.domain.PmStatus;
import com.crm.crm_backend.projects.domain.PmTask;
import com.crm.crm_backend.projects.domain.PmTaskLabel;
import com.crm.crm_backend.projects.domain.PmTaskPerson;
import com.crm.crm_backend.projects.infrastructure.PmActivityRepository;
import com.crm.crm_backend.projects.infrastructure.PmAttachmentRepository;
import com.crm.crm_backend.projects.infrastructure.PmCheckRepository;
import com.crm.crm_backend.projects.infrastructure.PmCommentRepository;
import com.crm.crm_backend.projects.infrastructure.PmMilestoneRepository;
import com.crm.crm_backend.projects.infrastructure.PmProjectRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskLabelRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskPersonRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Tasks and subtasks: the board, task details, people, labels, checklists, comments, links to other modules,
 * bulk changes, the trash and alerts.
 */
@Service("pmTaskService")
public class TaskService {

	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("MMM d", Locale.US);
	private static final int MAX_CHECKS = 50;
	private static final int MAX_PEOPLE = 20;
	private static final int MAX_LABELS = 20;
	private static final int MAX_BULK = 200;

	private final PmTaskRepository tasks;
	private final PmProjectRepository projects;
	private final PmCheckRepository checks;
	private final PmCommentRepository comments;
	private final PmActivityRepository activity;
	private final PmTaskPersonRepository people;
	private final PmTaskLabelRepository labels;
	private final PmAttachmentRepository attachments;
	private final PmMilestoneRepository milestones;
	private final PmSupport support;
	private final PmAccess access;
	private final PmAuditLog audit;
	private final OptionService options;
	private final PmAlertService alerts;
	private final PatientRepository patients;
	private final StaffMemberRepository staff;
	private final PmSla sla;
	private final QueueService queues;
	private final PmQueueRepository queueRepo;
	private final AutomationService automation;

	public TaskService(PmTaskRepository tasks, PmProjectRepository projects, PmCheckRepository checks, PmCommentRepository comments,
			PmActivityRepository activity, PmTaskPersonRepository people, PmTaskLabelRepository labels,
			PmAttachmentRepository attachments, PmMilestoneRepository milestones, PmSupport support, PmAccess access, PmAuditLog audit,
			OptionService options, PmAlertService alerts, PatientRepository patients, StaffMemberRepository staff, PmSla sla,
			@Lazy QueueService queues, PmQueueRepository queueRepo, @Lazy AutomationService automation) {
		this.tasks = tasks;
		this.projects = projects;
		this.checks = checks;
		this.comments = comments;
		this.activity = activity;
		this.people = people;
		this.labels = labels;
		this.attachments = attachments;
		this.milestones = milestones;
		this.support = support;
		this.access = access;
		this.audit = audit;
		this.options = options;
		this.alerts = alerts;
		this.patients = patients;
		this.staff = staff;
		this.sla = sla;
		this.queues = queues;
		this.queueRepo = queueRepo;
		this.automation = automation;
	}

	/* ── Lists ──────────────────────────────────────────────────────── */

	/**
	 * Tasks across every project the person can see (archived projects left out). mine = only tasks given to
	 * the signed-in person; from/to = due between (for the calendar); open = leave out finished tasks.
	 */
	@Transactional(readOnly = true)
	public List<TaskView> list(UserPrincipal p, boolean mine, boolean open, LocalDate from, LocalDate to) {
		support.require(p);
		UUID org = p.organizationId();
		List<PmTask> rows;
		if (from != null && to != null) {
			rows = tasks.findByOrganizationIdAndDueDateBetween(org, from, to);
			if (mine) {
				Set<UUID> assigned = tasks.findAssigned(org, p.userId()).stream().map(PmTask::getId).collect(Collectors.toSet());
				rows = rows.stream().filter(t -> assigned.contains(t.getId())).toList();
			}
		} else if (mine) {
			rows = tasks.findAssigned(org, p.userId());
		} else {
			rows = tasks.findByOrganizationId(org);
		}
		return views(p, visible(p, rows).stream()
				.filter(t -> !open || t.getCompletedAt() == null)
				.sorted(Comparator.comparing(PmTask::getDueDate, Comparator.nullsLast(Comparator.naturalOrder()))
						.thenComparing(PmTask::getCreatedAt))
				.toList());
	}

	/** The signed-in person's open tasks, counted for Home and My work. */
	@Transactional(readOnly = true)
	public Summary summary(UserPrincipal p) {
		support.require(p);
		UUID org = p.organizationId();
		LocalDate today = support.today(org);
		List<PmTask> mine = visible(p, tasks.findAssigned(org, p.userId())).stream().filter(t -> t.getCompletedAt() == null).toList();
		long dueToday = mine.stream().filter(t -> today.equals(t.getDueDate())).count();
		long overdue = mine.stream().filter(t -> t.getDueDate() != null && t.getDueDate().isBefore(today)).count();
		long week = mine.stream().filter(t -> t.getDueDate() != null && !t.getDueDate().isBefore(today)
				&& !t.getDueDate().isAfter(today.plusDays(7))).count();
		return new Summary(mine.size(), dueToday, overdue, week);
	}

	/** Tasks in projects this person can see that aren't archived. */
	private List<PmTask> visible(UserPrincipal p, List<PmTask> rows) {
		if (rows.isEmpty()) {
			return rows;
		}
		List<PmProject> list = projects.findAllById(rows.stream().map(PmTask::getProjectId).collect(Collectors.toSet()));
		Map<UUID, String> roles = access.roles(p, list);
		Set<UUID> ok = list.stream().filter(pr -> roles.containsKey(pr.getId()) && !pr.isArchived()).map(PmProject::getId)
				.collect(Collectors.toSet());
		return rows.stream().filter(t -> ok.contains(t.getProjectId())).toList();
	}

	/* ── One task ───────────────────────────────────────────────────── */

	/** Opens a task. Every view of a task linked to a patient goes in the audit trail. */
	@Transactional
	public TaskDetail detail(UserPrincipal p, UUID id) {
		support.require(p);
		Found f = find(p, id);
		if (f.task().isPatientLinked()) {
			audit.record(p, "TASK_VIEWED", f.project(), f.task(), "Opened a task linked to a patient");
		}
		return detailOf(p, f);
	}

	TaskDetail detailOf(UserPrincipal p, Found f) {
		PmTask t = f.task();
		Map<UUID, String> checkNames = support.names(checks.findByTaskIdOrderByPositionAsc(t.getId()).stream()
				.map(PmCheck::getSignedOffByUserId).toList());
		List<CheckView> checkList = checks.findByTaskIdOrderByPositionAsc(t.getId()).stream()
				.map(c -> new CheckView(c.getId(), c.getText(), c.isDone(), c.getPosition(), c.isRequiresSignOff(),
						c.getSignedOffByUserId(),
						c.getSignedOffByUserId() == null ? null : checkNames.get(c.getSignedOffByUserId()), c.getSignedOffAt()))
				.toList();
		List<PmComment> commentRows = comments.findByTaskIdOrderByCreatedAtAsc(t.getId());
		List<PmActivity> history = activity.findTop50ByTaskIdOrderByCreatedAtDesc(t.getId());
		List<PmAttachment> files = attachments.findByTaskIdOrderByCreatedAtAsc(t.getId());
		Set<UUID> ids = new HashSet<>();
		commentRows.forEach(c -> ids.add(c.getAuthorUserId()));
		history.forEach(a -> ids.add(a.getUserId()));
		files.forEach(a -> ids.add(a.getUploadedByUserId()));
		Map<UUID, String> names = support.names(ids);
		boolean admin = support.isAdmin(p);
		boolean canWork = PmAccess.atLeast(f.role(), PmAccess.MEMBER);
		boolean editor = PmAccess.atLeast(f.role(), PmAccess.EDITOR);
		List<CommentView> commentList = commentRows.stream()
				.map(c -> new CommentView(c.getId(), c.getAuthorUserId(), c.getAuthorUserId() == null ? "Utessa" : nameOr(names, c.getAuthorUserId()), c.getBody(), c.getCreatedAt(),
						admin || p.userId().equals(c.getAuthorUserId())))
				.toList();
		boolean seeVault = support.canLinkVault(p);
		List<AttachmentView> fileList = files.stream()
				.filter(a -> !"VAULT".equals(a.getKind()) || seeVault)
				.map(a -> new AttachmentView(a.getId(), a.getKind(), a.getName(), a.getUrl(), a.getContentType(), a.getSizeBytes(),
						a.getVaultFileId(), nameOr(names, a.getUploadedByUserId()), a.getCreatedAt(),
						canWork && (editor || p.userId().equals(a.getUploadedByUserId()))))
				.toList();
		List<ActivityView> historyList = history.stream()
				.map(a -> new ActivityView(a.getId(), a.getTaskId(), nameOr(names, a.getUserId()), a.getText(), a.getCreatedAt()))
				.toList();
		List<TaskView> subs = t.getParentId() == null ? views(p, tasks.findByParentIdOrderByPositionAsc(t.getId())) : List.of();
		boolean watching = people.findByTaskId(t.getId()).stream()
				.anyMatch(x -> PmTaskPerson.WATCHER.equals(x.getKind()) && p.userId().equals(x.getUserId()));
		return new TaskDetail(views(p, List.of(t)).get(0), subs, checkList, commentList, fileList, historyList, canDelete(p, f), watching);
	}

	@Transactional
	public TaskDetail create(UserPrincipal p, UUID projectId, TaskRequest r) {
		support.require(p);
		UUID org = p.organizationId();
		PmProject project = access.project(p, projectId);
		String role = access.require(p, project, PmAccess.MEMBER, "Viewers can read and comment, but can't add tasks.");
		requireNotArchived(project);
		PmTask t = new PmTask();
		t.setOrganizationId(org);
		t.setProjectId(project.getId());
		if (r.parentId() != null) {
			PmTask parent = tasks.findByIdAndOrganizationId(r.parentId(), org)
					.filter(x -> x.getProjectId().equals(project.getId()))
					.orElseThrow(() -> ApiException.badRequest("The main task wasn't found. Reload the page."));
			if (parent.getParentId() != null) {
				throw ApiException.badRequest("A subtask can't have its own subtasks.");
			}
			t.setParentId(parent.getId());
		}
		t.setTitle(PmSupport.required(r.title(), 300, "A task name"));
		t.setNotes(PmSupport.clean(r.notes(), 10000));
		PmStatus status = r.statusId() == null ? support.firstOpen(org, project.getId()) : support.statusForProject(org, project.getId(), r.statusId());
		t.setStatusId(status.getId());
		t.setCompletedAt(status.isDone() ? Instant.now() : null);
		setDates(t, r.startDate(), r.dueDate());
		t.setPriority(priority(r.priority()));
		t.setCategoryId(options.check(org, OptionService.CATEGORY, r.categoryId()));
		t.setDepartmentId(options.check(org, OptionService.DEPARTMENT, r.departmentId()));
		t.setLocationId(options.check(org, OptionService.LOCATION, r.locationId()));
		t.setMilestoneId(milestone(project, r.milestoneId()));
		UUID reporter = r.reporterUserId() == null ? p.userId() : r.reporterUserId();
		support.requireAssignable(org, reporter);
		t.setReporterUserId(reporter);
		t.setCreatedByUserId(p.userId());
		t.setPosition(t.getParentId() == null ? tasks.maxPosition(project.getId(), status.getId()) + 1 : tasks.maxChildPosition(t.getParentId()) + 1);
		applyLink(p, t, r.linkType(), r.linkId());
		t.setClinical(Boolean.TRUE.equals(r.clinical()) || t.isPatientLinked());
		if (r.queueId() != null) {
			t.setQueueId(queues.require(org, r.queueId()).getId());
		}
		sla.apply(t);
		tasks.save(t);
		List<UUID> assignees = cleanIds(r.assigneeIds(), MAX_PEOPLE, "assignees");
		assignees.forEach(u -> support.requireAssignable(org, u));
		setPeople(project, t, PmTaskPerson.ASSIGNEE, assignees);
		setPeople(project, t, PmTaskPerson.WATCHER, cleanIds(r.watcherIds(), MAX_PEOPLE, "watchers"));
		setLabels(org, t, cleanIds(r.labelIds(), MAX_LABELS, "labels"));
		log(p, t, t.getParentId() == null ? "created this task" : "created this subtask");
		audit.record(p, "TASK_CREATED", project, t, assignees.isEmpty() ? null : "Assigned to " + namesOf(assignees));
		alertAssigned(p, t, project, assignees);
		if ("STAT".equals(t.getPriority())) {
			alertStat(p, t, project);
			automation.onTaskEvent(org, "TASK_STAT", t, project, p.userId());
		}
		automation.onTaskEvent(org, "TASK_CREATED", t, project, p.userId());
		if (status.isDone()) {
			automation.onTaskEvent(org, "TASK_DONE", t, project, p.userId());
		}
		return detailOf(p, new Found(t, project, role));
	}

	@Transactional
	public TaskDetail update(UserPrincipal p, UUID id, TaskRequest r) {
		support.require(p);
		UUID org = p.organizationId();
		Found f = find(p, id);
		requireCanWork(f);
		requireNotArchived(f.project());
		PmTask t = f.task();
		PmProject project = f.project();
		List<String> changes = new ArrayList<>();

		String title = PmSupport.required(r.title(), 300, "A task name");
		if (!title.equals(t.getTitle())) {
			changes.add("renamed this to \"" + title + "\"");
			t.setTitle(title);
		}
		String notes = PmSupport.clean(r.notes(), 10000);
		if (!Objects.equals(notes, t.getNotes())) {
			changes.add("changed the notes");
			t.setNotes(notes);
		}
		String statusLine = null;
		boolean becameDone = false;
		if (r.statusId() != null && !r.statusId().equals(t.getStatusId())) {
			PmStatus next = support.statusForProject(org, project.getId(), r.statusId());
			becameDone = next.isDone() && t.getCompletedAt() == null;
			statusLine = changeStatus(t, next);
			changes.add(statusLine);
		}
		if (!Objects.equals(t.getDueDate(), r.dueDate())) {
			changes.add(r.dueDate() == null ? "removed the due date" : "set the due date to " + DAY.format(r.dueDate()));
		}
		if (!Objects.equals(t.getStartDate(), r.startDate())) {
			changes.add(r.startDate() == null ? "removed the start date" : "set the start date to " + DAY.format(r.startDate()));
		}
		setDates(t, r.startDate(), r.dueDate());
		String priority = priority(r.priority());
		boolean becameStat = "STAT".equals(priority) && !"STAT".equals(t.getPriority());
		if (!priority.equals(t.getPriority())) {
			changes.add("set priority to " + priorityLabel(priority));
			t.setPriority(priority);
		}
		UUID category = options.check(org, OptionService.CATEGORY, r.categoryId());
		if (!Objects.equals(category, t.getCategoryId())) {
			changes.add("changed the category");
			t.setCategoryId(category);
		}
		UUID department = options.check(org, OptionService.DEPARTMENT, r.departmentId());
		if (!Objects.equals(department, t.getDepartmentId())) {
			changes.add("changed the department");
			t.setDepartmentId(department);
		}
		UUID location = options.check(org, OptionService.LOCATION, r.locationId());
		if (!Objects.equals(location, t.getLocationId())) {
			changes.add("changed the location");
			t.setLocationId(location);
		}
		UUID milestone = milestone(project, r.milestoneId());
		if (!Objects.equals(milestone, t.getMilestoneId())) {
			changes.add(milestone == null ? "removed the milestone" : "moved this to a milestone");
			t.setMilestoneId(milestone);
		}
		if (r.reporterUserId() != null && !r.reporterUserId().equals(t.getReporterUserId())) {
			support.requireAssignable(org, r.reporterUserId());
			t.setReporterUserId(r.reporterUserId());
			changes.add("made " + support.name(r.reporterUserId()) + " the reporter");
		}
		String linkBefore = t.getLinkType() + ":" + t.getLinkId();
		applyLink(p, t, r.linkType(), r.linkId());
		if (!linkBefore.equals(t.getLinkType() + ":" + t.getLinkId())) {
			changes.add(t.getLinkType() == null ? "removed the link" : "linked a record");
		}
		if (r.clinical() != null && r.clinical() != t.isClinical()) {
			t.setClinical(r.clinical());
			changes.add(t.isClinical() ? "marked clinical" : "cleared clinical");
		}
		if (t.isPatientLinked()) {
			t.setClinical(true);
		}
		if (r.queueId() != null && !r.queueId().equals(t.getQueueId())) {
			queues.require(org, r.queueId());
			t.setQueueId(r.queueId());
			changes.add("sent to a queue");
		}
		sla.apply(t);
		tasks.save(t);

		List<UUID> before = peopleOf(t.getId(), PmTaskPerson.ASSIGNEE);
		List<UUID> after = r.assigneeIds() == null ? before : cleanIds(r.assigneeIds(), MAX_PEOPLE, "assignees");
		List<UUID> added = after.stream().filter(u -> !before.contains(u)).toList();
		List<UUID> removed = before.stream().filter(u -> !after.contains(u)).toList();
		added.forEach(u -> support.requireAssignable(org, u));
		if (!added.isEmpty() || !removed.isEmpty()) {
			setPeople(project, t, PmTaskPerson.ASSIGNEE, after);
			if (!added.isEmpty()) {
				changes.add("gave this to " + namesOf(added));
			}
			if (!removed.isEmpty()) {
				changes.add("took " + namesOf(removed) + " off this");
			}
			audit.record(p, "TASK_REASSIGNED", project, t,
					"Assignees: " + (after.isEmpty() ? "nobody" : namesOf(after)) + (before.isEmpty() ? "" : " (was " + namesOf(before) + ")"));
		}
		if (r.watcherIds() != null) {
			setPeople(project, t, PmTaskPerson.WATCHER, cleanIds(r.watcherIds(), MAX_PEOPLE, "watchers"));
		}
		if (r.labelIds() != null) {
			List<UUID> labelIds = cleanIds(r.labelIds(), MAX_LABELS, "labels");
			Set<UUID> old = labels.findByTaskId(t.getId()).stream().map(PmTaskLabel::getLabelId).collect(Collectors.toSet());
			if (!old.equals(new HashSet<>(labelIds))) {
				setLabels(org, t, labelIds);
				changes.add("changed the labels");
			}
		}
		changes.forEach(c -> log(p, t, c));
		if (statusLine != null) {
			audit.record(p, "TASK_STATUS", project, t, statusLine);
		}
		String statusDone = statusLine;
		List<String> edits = changes.stream()
				.filter(c -> !c.equals(statusDone) && !c.startsWith("gave this to") && !c.startsWith("took ")).toList();
		if (!edits.isEmpty()) {
			audit.record(p, "TASK_EDITED", project, t, String.join("; ", edits));
		}
		alertAssigned(p, t, project, added);
		if (becameStat) {
			alertStat(p, t, project);
			automation.onTaskEvent(org, "TASK_STAT", t, project, p.userId());
		}
		if (becameDone) {
			automation.onTaskEvent(org, "TASK_DONE", t, project, p.userId());
		}
		if (!becameStat && changes.stream().anyMatch(c -> c.startsWith("set priority"))) {
			automation.onTaskEvent(org, "PRIORITY_IS", t, project, p.userId());
		}
		return detailOf(p, new Found(t, project, f.role()));
	}

	/** Drag on the board: put the task into a status at a place (0 = top). */
	@Transactional
	public TaskView move(UserPrincipal p, UUID id, MoveRequest r) {
		support.require(p);
		UUID org = p.organizationId();
		Found f = find(p, id);
		requireCanWork(f);
		requireNotArchived(f.project());
		PmTask t = f.task();
		PmStatus target = r.statusId() == null ? support.status(org, t.getStatusId()) : support.statusForProject(org, f.project().getId(), r.statusId());
		boolean becameDone = false;
		if (!target.getId().equals(t.getStatusId())) {
			becameDone = target.isDone() && t.getCompletedAt() == null;
			String line = changeStatus(t, target);
			log(p, t, line);
			audit.record(p, "TASK_STATUS", f.project(), t, line);
		}
		if (t.getParentId() == null) {
			List<PmTask> column = new ArrayList<>(tasks.findByProjectIdAndStatusIdAndParentIdIsNullOrderByPositionAsc(t.getProjectId(), target.getId()));
			column.removeIf(x -> x.getId().equals(t.getId()));
			int index = r.index() == null ? column.size() : Math.max(0, Math.min(r.index(), column.size()));
			column.add(index, t);
			for (int i = 0; i < column.size(); i++) {
				column.get(i).setPosition(i);
			}
			tasks.saveAll(column);
		} else {
			tasks.save(t);
		}
		if (becameDone) {
			automation.onTaskEvent(org, "TASK_DONE", t, f.project(), p.userId());
		}
		return views(p, List.of(t)).get(0);
	}

	/** Puts the task (and its subtasks) in the trash for 30 days. */
	@Transactional
	public void delete(UserPrincipal p, UUID id) {
		support.require(p);
		Found f = find(p, id);
		if (!canDelete(p, f)) {
			throw ApiException.forbidden("Only the person who added this task, an editor or the project lead can delete it.");
		}
		trash(p, f);
	}

	private void trash(UserPrincipal p, Found f) {
		PmTask t = f.task();
		PmActivity a = new PmActivity();
		a.setOrganizationId(t.getOrganizationId());
		a.setProjectId(t.getProjectId());
		a.setUserId(p.userId());
		a.setText(PmSupport.clean("moved the task \"" + t.getTitle() + "\" to the trash", 500));
		activity.save(a);
		audit.record(p, "TASK_TRASHED", f.project(), t, "Moved to the trash");
		Instant now = Instant.now();
		t.setDeletedAt(now);
		t.setDeletedByUserId(p.userId());
		tasks.save(t);
		tasks.trashChildren(t.getId(), now, p.userId());
	}

	/** Follow or stop following a task (anyone who can see it). */
	@Transactional
	public TaskDetail watch(UserPrincipal p, UUID id, boolean on) {
		support.require(p);
		Found f = find(p, id);
		List<PmTaskPerson> rows = people.findByTaskId(f.task().getId());
		PmTaskPerson mine = rows.stream().filter(x -> PmTaskPerson.WATCHER.equals(x.getKind()) && p.userId().equals(x.getUserId()))
				.findFirst().orElse(null);
		if (on && mine == null) {
			PmTaskPerson w = new PmTaskPerson();
			w.setOrganizationId(p.organizationId());
			w.setTaskId(f.task().getId());
			w.setUserId(p.userId());
			w.setKind(PmTaskPerson.WATCHER);
			people.save(w);
		} else if (!on && mine != null) {
			people.delete(mine);
		}
		people.flush();
		return detailOf(p, f);
	}

	/* ── Bulk ───────────────────────────────────────────────────────── */

	/** One change to many tasks. Tasks the person can't change are skipped and listed in the result. */
	@Transactional
	public BulkResult bulk(UserPrincipal p, BulkRequest r) {
		support.require(p);
		UUID org = p.organizationId();
		List<UUID> ids = r == null || r.taskIds() == null ? List.of() : r.taskIds().stream().filter(Objects::nonNull).distinct().toList();
		if (ids.isEmpty()) {
			throw ApiException.badRequest("Pick at least one task.");
		}
		if (ids.size() > MAX_BULK) {
			throw ApiException.badRequest("You can change up to " + MAX_BULK + " tasks at once.");
		}
		String action = r.action() == null ? "" : r.action().trim().toUpperCase(Locale.ROOT);
		// Check the change itself once, before touching any task.
		PmStatus status = null;
		String priority = null;
		PmProject target = null;
		switch (action) {
			case "STATUS" -> {
				if (r.statusId() == null) {
					throw ApiException.badRequest("Pick a status.");
				}
				status = support.status(org, r.statusId()); // validated per-task in loop when project-aware
			}
			case "ADD_ASSIGNEE" -> {
				if (r.userId() == null) {
					throw ApiException.badRequest("Pick a person.");
				}
				support.requireAssignable(org, r.userId());
			}
			case "SET_ASSIGNEE" -> support.requireAssignable(org, r.userId());
			case "PRIORITY" -> priority = priority(r.priority());
			case "DUE_DATE", "START_DATE", "DELETE" -> {
			}
			case "ADD_LABEL", "REMOVE_LABEL" -> {
				if (r.labelId() == null) {
					throw ApiException.badRequest("Pick a label.");
				}
				options.check(org, OptionService.LABEL, r.labelId());
			}
			case "MOVE" -> {
				if (r.projectId() == null) {
					throw ApiException.badRequest("Pick a project.");
				}
				target = access.project(p, r.projectId());
				access.require(p, target, PmAccess.MEMBER, "You can't add tasks to that project.");
				requireNotArchived(target);
			}
			default -> throw ApiException.badRequest("That change isn't available.");
		}
		int changed = 0;
		List<String> problems = new ArrayList<>();
		for (UUID id : ids) {
			Found f;
			try {
				f = find(p, id);
			} catch (ApiException e) {
				problems.add("A task wasn't found (it may have been deleted).");
				continue;
			}
			PmTask t = f.task();
			String name = "\"" + PmSupport.clean(t.getTitle(), 60) + "\"";
			if ("DELETE".equals(action)) {
				if (!canDelete(p, f)) {
					problems.add(name + ": you can't delete this task.");
					continue;
				}
				trash(p, f);
				changed++;
				continue;
			}
			if (!PmAccess.atLeast(f.role(), PmAccess.MEMBER)) {
				problems.add(name + ": viewers can't change tasks.");
				continue;
			}
			if (f.project().isArchived()) {
				problems.add(name + ": its project is archived.");
				continue;
			}
			if (applyBulk(p, f, action, r, status, priority, target, name, problems)) {
				changed++;
			}
		}
		return new BulkResult(changed, ids.size() - changed, problems.stream().limit(20).toList());
	}

	/** Applies one bulk change to one task; returns false when nothing changed. */
	private boolean applyBulk(UserPrincipal p, Found f, String action, BulkRequest r, PmStatus status, String priority, PmProject target,
			String name, List<String> problems) {
		PmTask t = f.task();
		UUID org = p.organizationId();
		switch (action) {
			case "STATUS" -> {
				if (status.getId().equals(t.getStatusId())) {
					return false;
				}
				String line = changeStatus(t, status);
				tasks.save(t);
				log(p, t, line);
				audit.record(p, "TASK_STATUS", f.project(), t, line);
				return true;
			}
			case "ADD_ASSIGNEE", "SET_ASSIGNEE" -> {
				List<UUID> before = peopleOf(t.getId(), PmTaskPerson.ASSIGNEE);
				List<UUID> after;
				if ("ADD_ASSIGNEE".equals(action)) {
					if (before.contains(r.userId())) {
						return false;
					}
					if (before.size() >= MAX_PEOPLE) {
						problems.add(name + ": already has " + MAX_PEOPLE + " assignees.");
						return false;
					}
					after = new ArrayList<>(before);
					after.add(r.userId());
				} else {
					after = r.userId() == null ? List.of() : List.of(r.userId());
					if (new HashSet<>(after).equals(new HashSet<>(before))) {
						return false;
					}
				}
				setPeople(f.project(), t, PmTaskPerson.ASSIGNEE, after);
				touch(t);
				log(p, t, after.isEmpty() ? "removed the assignees" : "gave this to " + namesOf(after));
				audit.record(p, "TASK_REASSIGNED", f.project(), t, "Assignees: " + (after.isEmpty() ? "nobody" : namesOf(after))
						+ (before.isEmpty() ? "" : " (was " + namesOf(before) + ")"));
				alertAssigned(p, t, f.project(), after.stream().filter(u -> !before.contains(u)).toList());
				return true;
			}
			case "PRIORITY" -> {
				if (priority.equals(t.getPriority())) {
					return false;
				}
				t.setPriority(priority);
				tasks.save(t);
				log(p, t, "set priority to " + priorityLabel(priority));
				audit.record(p, "TASK_EDITED", f.project(), t, "set priority to " + priorityLabel(priority));
				if ("STAT".equals(priority)) {
					alertStat(p, t, f.project());
				}
				return true;
			}
			case "DUE_DATE", "START_DATE" -> {
				boolean due = "DUE_DATE".equals(action);
				LocalDate day = due ? r.dueDate() : r.startDate();
				if (Objects.equals(due ? t.getDueDate() : t.getStartDate(), day)) {
					return false;
				}
				LocalDate start = due ? t.getStartDate() : day;
				LocalDate end = due ? day : t.getDueDate();
				if (start != null && end != null && end.isBefore(start)) {
					problems.add(name + ": the due date would be before the start date.");
					return false;
				}
				t.setStartDate(start);
				t.setDueDate(end);
				tasks.save(t);
				String line = day == null ? "removed the " + (due ? "due" : "start") + " date"
						: "set the " + (due ? "due" : "start") + " date to " + DAY.format(day);
				log(p, t, line);
				audit.record(p, "TASK_EDITED", f.project(), t, line);
				return true;
			}
			case "ADD_LABEL", "REMOVE_LABEL" -> {
				List<PmTaskLabel> current = labels.findByTaskId(t.getId());
				PmTaskLabel has = current.stream().filter(l -> l.getLabelId().equals(r.labelId())).findFirst().orElse(null);
				if ("ADD_LABEL".equals(action)) {
					if (has != null) {
						return false;
					}
					if (current.size() >= MAX_LABELS) {
						problems.add(name + ": already has " + MAX_LABELS + " labels.");
						return false;
					}
					PmTaskLabel l = new PmTaskLabel();
					l.setOrganizationId(org);
					l.setTaskId(t.getId());
					l.setLabelId(r.labelId());
					labels.save(l);
				} else {
					if (has == null) {
						return false;
					}
					labels.delete(has);
				}
				touch(t);
				log(p, t, "changed the labels");
				return true;
			}
			case "MOVE" -> {
				if (target.getId().equals(t.getProjectId())) {
					return false;
				}
				if (t.getParentId() != null) {
					problems.add(name + ": subtasks move with their main task.");
					return false;
				}
				moveToProject(p, f, target);
				return true;
			}
			default -> {
				return false;
			}
		}
	}

	private void moveToProject(UserPrincipal p, Found f, PmProject target) {
		PmTask t = f.task();
		PmProject from = f.project();
		List<PmTask> family = new ArrayList<>();
		family.add(t);
		family.addAll(tasks.findByParentIdOrderByPositionAsc(t.getId()));
		t.setPosition(tasks.maxPosition(target.getId(), t.getStatusId()) + 1);
		for (PmTask x : family) {
			x.setProjectId(target.getId());
			x.setMilestoneId(null);
			tasks.save(x);
			for (UUID u : peopleOf(x.getId(), PmTaskPerson.ASSIGNEE)) {
				access.ensureMember(target, u);
			}
		}
		log(p, t, "moved this from " + from.getName() + " to " + target.getName());
		audit.record(p, "TASK_MOVED", target, t, "Moved from the project " + from.getName());
	}

	/* ── Checklist ──────────────────────────────────────────────────── */

	@Transactional
	public TaskDetail addCheck(UserPrincipal p, UUID taskId, CheckRequest r) {
		support.require(p);
		Found f = find(p, taskId);
		requireCanWork(f);
		PmTask t = f.task();
		List<PmCheck> list = checks.findByTaskIdOrderByPositionAsc(t.getId());
		if (list.size() >= MAX_CHECKS) {
			throw ApiException.badRequest("A task can have up to " + MAX_CHECKS + " checklist items.");
		}
		PmCheck c = new PmCheck();
		c.setOrganizationId(t.getOrganizationId());
		c.setTaskId(t.getId());
		c.setText(PmSupport.required(r.text(), 300, "The checklist item"));
		c.setDone(Boolean.TRUE.equals(r.done()));
		c.setRequiresSignOff(Boolean.TRUE.equals(r.requiresSignOff()));
		if (c.isDone() && c.isRequiresSignOff()) {
			c.setSignedOffByUserId(p.userId());
			c.setSignedOffAt(Instant.now());
		}
		c.setPosition(list.isEmpty() ? 0 : list.get(list.size() - 1).getPosition() + 1);
		checks.save(c);
		touch(t);
		return detailOf(p, f);
	}

	@Transactional
	public TaskDetail updateCheck(UserPrincipal p, UUID checkId, CheckRequest r) {
		support.require(p);
		PmCheck c = checks.findByIdAndOrganizationId(checkId, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Checklist item not found."));
		Found f = find(p, c.getTaskId());
		requireCanWork(f);
		if (r.text() != null) {
			c.setText(PmSupport.required(r.text(), 300, "The checklist item"));
		}
		if (r.requiresSignOff() != null) {
			c.setRequiresSignOff(r.requiresSignOff());
		}
		if (Boolean.TRUE.equals(r.signOff()) || (Boolean.TRUE.equals(r.done()) && c.isRequiresSignOff())) {
			c.setDone(true);
			c.setSignedOffByUserId(p.userId());
			c.setSignedOffAt(Instant.now());
		} else if (r.done() != null) {
			c.setDone(r.done());
			if (!r.done()) {
				c.setSignedOffByUserId(null);
				c.setSignedOffAt(null);
			}
		}
		checks.save(c);
		touch(f.task());
		return detailOf(p, f);
	}

	@Transactional
	public TaskDetail deleteCheck(UserPrincipal p, UUID checkId) {
		support.require(p);
		PmCheck c = checks.findByIdAndOrganizationId(checkId, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Checklist item not found."));
		Found f = find(p, c.getTaskId());
		requireCanWork(f);
		checks.delete(c);
		touch(f.task());
		return detailOf(p, f);
	}

	/* ── Comments ───────────────────────────────────────────────────── */

	/** Anyone who can see the task may comment, viewers too. */
	@Transactional
	public TaskDetail addComment(UserPrincipal p, UUID taskId, CommentRequest r) {
		support.require(p);
		Found f = find(p, taskId);
		PmTask t = f.task();
		PmComment c = new PmComment();
		c.setOrganizationId(t.getOrganizationId());
		c.setTaskId(t.getId());
		c.setAuthorUserId(p.userId());
		c.setBody(PmSupport.required(r.body(), 5000, "A comment"));
		comments.save(c);
		touch(t);
		String who = support.name(p.userId());
		Set<UUID> to = new HashSet<>(followers(t));
		to.add(f.project().getOwnerUserId());
		notifyVisible(p, f.project(), to, PmAlertService.safeAlert("COMMENT",
				who + " commented on \"" + t.getTitle() + "\"", PmSupport.clean(c.getBody(), 300), link(t), null, t));
		return detailOf(p, f);
	}

	@Transactional
	public TaskDetail deleteComment(UserPrincipal p, UUID commentId) {
		support.require(p);
		PmComment c = comments.findByIdAndOrganizationId(commentId, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Comment not found."));
		if (!p.userId().equals(c.getAuthorUserId()) && !support.isAdmin(p)) {
			throw ApiException.forbidden("You can only delete your own comments.");
		}
		Found f = find(p, c.getTaskId());
		comments.delete(c);
		audit.record(p, "COMMENT_DELETED", f.project(), f.task(), PmSupport.clean(c.getBody(), 200));
		return detailOf(p, f);
	}

	/* ── Views ──────────────────────────────────────────────────────── */

	/** Task rows with names, status, people, labels, counts and only the links this person may see. */
	public List<TaskView> views(UserPrincipal p, List<PmTask> rows) {
		if (rows.isEmpty()) {
			return List.of();
		}
		UUID org = p.organizationId();
		Map<UUID, PmStatus> statusById = new HashMap<>();
		for (UUID sid : rows.stream().map(PmTask::getStatusId).collect(Collectors.toSet())) {
			try {
				statusById.put(sid, support.status(org, sid));
			} catch (RuntimeException ignored) {
				// dropped status
			}
		}
		Set<UUID> projectIds = rows.stream().map(PmTask::getProjectId).collect(Collectors.toSet());
		List<PmProject> projectList = projects.findAllById(projectIds);
		Map<UUID, PmProject> projectById = projectList.stream().collect(Collectors.toMap(PmProject::getId, Function.identity()));
		Map<UUID, String> roles = access.roles(p, projectList);
		List<UUID> ids = rows.stream().map(PmTask::getId).toList();

		Map<UUID, List<PmTaskPerson>> peopleByTask = people.findByTaskIdIn(ids).stream().collect(Collectors.groupingBy(PmTaskPerson::getTaskId));
		Map<UUID, List<UUID>> labelsByTask = labels.findByTaskIdIn(ids).stream()
				.collect(Collectors.groupingBy(PmTaskLabel::getTaskId, Collectors.mapping(PmTaskLabel::getLabelId, Collectors.toList())));
		Map<UUID, Long> fileCount = attachments.findByTaskIdIn(ids).stream()
				.collect(Collectors.groupingBy(PmAttachment::getTaskId, Collectors.counting()));
		Map<UUID, List<PmTask>> subsByParent = tasks.findByParentIdIn(ids).stream().collect(Collectors.groupingBy(PmTask::getParentId));
		Set<UUID> parentIds = rows.stream().map(PmTask::getParentId).filter(Objects::nonNull).collect(Collectors.toSet());
		Map<UUID, String> parentTitles = parentIds.isEmpty() ? Map.of()
				: tasks.findAllById(parentIds).stream().collect(Collectors.toMap(PmTask::getId, PmTask::getTitle));
		Set<UUID> milestoneIds = rows.stream().map(PmTask::getMilestoneId).filter(Objects::nonNull).collect(Collectors.toSet());
		Map<UUID, String> milestoneNames = milestoneIds.isEmpty() ? Map.of()
				: milestones.findAllById(milestoneIds).stream().collect(Collectors.toMap(PmMilestone::getId, PmMilestone::getName));

		Set<UUID> personIds = new HashSet<>();
		rows.forEach(t -> {
			personIds.add(t.getCreatedByUserId());
			personIds.add(t.getReporterUserId());
		});
		peopleByTask.values().forEach(l -> l.forEach(x -> personIds.add(x.getUserId())));
		Map<UUID, String> names = support.names(personIds);
		Map<UUID, List<PmCheck>> checkMap = checks.findByTaskIdIn(ids).stream().collect(Collectors.groupingBy(PmCheck::getTaskId));
		Map<UUID, Long> commentCount = comments.findByTaskIdIn(ids).stream()
				.collect(Collectors.groupingBy(PmComment::getTaskId, Collectors.counting()));
		boolean seePatients = rows.stream().anyMatch(PmTask::isPatientLinked) && support.canLinkPatients(p);
		boolean seeProviders = rows.stream().anyMatch(t -> "PROVIDER".equals(t.getLinkType())) && support.canLinkProviders(p);
		LocalDate today = support.today(org);
		Set<UUID> queueIds = rows.stream().map(PmTask::getQueueId).filter(Objects::nonNull).collect(Collectors.toSet());
		Map<UUID, String> queueNames = queueIds.isEmpty() ? Map.of()
				: queueRepo.findAllById(queueIds).stream().collect(Collectors.toMap(com.crm.crm_backend.projects.domain.PmQueue::getId,
						com.crm.crm_backend.projects.domain.PmQueue::getName));
		List<TaskView> out = new ArrayList<>(rows.size());
		for (PmTask t : rows) {
			PmStatus s = statusById.get(t.getStatusId());
			boolean done = t.getCompletedAt() != null;
			List<PmCheck> cl = checkMap.getOrDefault(t.getId(), List.of());
			List<PmTask> subs = subsByParent.getOrDefault(t.getId(), List.of());
			List<PmTaskPerson> ppl = peopleByTask.getOrDefault(t.getId(), List.of());
			List<Ref> assignees = ppl.stream().filter(x -> PmTaskPerson.ASSIGNEE.equals(x.getKind()))
					.map(x -> new Ref(x.getUserId(), nameOr(names, x.getUserId())))
					.sorted(Comparator.comparing(Ref::name, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))).toList();
			List<UUID> watchers = ppl.stream().filter(x -> PmTaskPerson.WATCHER.equals(x.getKind())).map(PmTaskPerson::getUserId).toList();
			LinkView link = null;
			if (t.getLinkType() != null && ((t.isPatientLinked() && seePatients) || ("PROVIDER".equals(t.getLinkType()) && seeProviders))) {
				link = new LinkView(t.getLinkType(), t.getLinkId(), t.getLinkLabel());
			}
			PmProject pr = projectById.get(t.getProjectId());
			boolean canEdit = pr != null && !pr.isArchived() && PmAccess.atLeast(roles.get(t.getProjectId()), PmAccess.MEMBER);
			String queueName = t.getQueueId() == null ? null : queueNames.get(t.getQueueId());
			out.add(new TaskView(t.getId(), t.getProjectId(), pr == null ? null : pr.getName(), t.getParentId(),
					t.getParentId() == null ? null : parentTitles.get(t.getParentId()), t.getMilestoneId(),
					t.getMilestoneId() == null ? null : milestoneNames.get(t.getMilestoneId()), t.getTitle(), t.getNotes(),
					t.getStatusId(), s == null ? null : s.getName(), s == null ? "gray" : s.getTone(), done, assignees, watchers,
					t.getReporterUserId(), t.getReporterUserId() == null ? null : nameOr(names, t.getReporterUserId()),
					t.getStartDate(), t.getDueDate(), t.getPriority(), t.getCategoryId(), t.getDepartmentId(), t.getLocationId(),
					labelsByTask.getOrDefault(t.getId(), List.of()), t.getPosition(),
					!done && t.getDueDate() != null && t.getDueDate().isBefore(today),
					(int) cl.stream().filter(PmCheck::isDone).count(), cl.size(),
					(int) subs.stream().filter(x -> x.getCompletedAt() != null).count(), subs.size(),
					commentCount.getOrDefault(t.getId(), 0L).intValue(), fileCount.getOrDefault(t.getId(), 0L).intValue(), link,
					t.getCreatedByUserId(), t.getCreatedByUserId() == null ? null : nameOr(names, t.getCreatedByUserId()),
					t.getCompletedAt(), t.getCreatedAt(), t.getUpdatedAt(), canEdit, t.isClinical(), t.getQueueId(), queueName,
					t.getSlaPolicyId(), t.getSlaDueAt(), t.getSlaBreachedAt() != null, t.getEscalatedAt() != null,
					t.getRecurrenceId()));
		}
		return out;
	}

	/* ── Helpers ────────────────────────────────────────────────────── */

	/** A task, its project and the person's role in it. */
	record Found(PmTask task, PmProject project, String role) {
	}

	/** The task, if this person can see its project; otherwise "not found". */
	Found find(UserPrincipal p, UUID id) {
		PmTask t = tasks.findByIdAndOrganizationId(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Task not found. It may have been deleted."));
		PmProject pr = projects.findByIdAndOrganizationId(t.getProjectId(), p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Task not found. It may have been deleted."));
		String role = access.role(p, pr);
		if (role == null) {
			throw ApiException.notFound("Task not found. It may have been deleted.");
		}
		return new Found(t, pr, role);
	}

	static void requireCanWork(Found f) {
		if (!PmAccess.atLeast(f.role(), PmAccess.MEMBER)) {
			throw ApiException.forbidden("Viewers can read and comment, but can't change tasks.");
		}
	}

	static void requireNotArchived(PmProject pr) {
		if (pr.isArchived()) {
			throw ApiException.badRequest("This project is archived. Restore it before changing its tasks.");
		}
	}

	private boolean canDelete(UserPrincipal p, Found f) {
		if (PmAccess.atLeast(f.role(), PmAccess.EDITOR)) {
			return true;
		}
		PmTask t = f.task();
		return PmAccess.atLeast(f.role(), PmAccess.MEMBER)
				&& (p.userId().equals(t.getCreatedByUserId()) || p.userId().equals(t.getReporterUserId()));
	}

	private UUID milestone(PmProject pr, UUID id) {
		if (id == null) {
			return null;
		}
		return milestones.findByIdAndOrganizationId(id, pr.getOrganizationId()).filter(m -> m.getProjectId().equals(pr.getId()))
				.map(PmMilestone::getId).orElseThrow(() -> ApiException.badRequest("That milestone isn't in this project."));
	}

	List<UUID> peopleOf(UUID taskId, String kind) {
		return people.findByTaskId(taskId).stream().filter(x -> kind.equals(x.getKind())).map(PmTaskPerson::getUserId).toList();
	}

	/** Assignees, watchers and the reporter: who hears about changes to a task. */
	private Set<UUID> followers(PmTask t) {
		Set<UUID> out = new HashSet<>();
		people.findByTaskId(t.getId()).forEach(x -> out.add(x.getUserId()));
		out.add(t.getReporterUserId());
		out.add(t.getCreatedByUserId());
		out.remove(null);
		return out;
	}

	/** Replaces the assignees or watchers of a task. Assignees of a private project are added to it. */
	private void setPeople(PmProject pr, PmTask t, String kind, List<UUID> wanted) {
		List<PmTaskPerson> current = people.findByTaskId(t.getId()).stream().filter(x -> kind.equals(x.getKind())).toList();
		Set<UUID> want = new LinkedHashSet<>(wanted);
		for (PmTaskPerson x : current) {
			if (!want.remove(x.getUserId())) {
				people.delete(x);
			}
		}
		for (UUID u : want) {
			if (PmTaskPerson.WATCHER.equals(kind) && !access.canSee(u, pr)) {
				continue;
			}
			PmTaskPerson x = new PmTaskPerson();
			x.setOrganizationId(t.getOrganizationId());
			x.setTaskId(t.getId());
			x.setUserId(u);
			x.setKind(kind);
			people.save(x);
			if (PmTaskPerson.ASSIGNEE.equals(kind)) {
				access.ensureMember(pr, u);
			}
		}
		people.flush();
	}

	private void setLabels(UUID org, PmTask t, List<UUID> wanted) {
		wanted.forEach(id -> options.check(org, OptionService.LABEL, id));
		Set<UUID> want = new LinkedHashSet<>(wanted);
		for (PmTaskLabel l : labels.findByTaskId(t.getId())) {
			if (!want.remove(l.getLabelId())) {
				labels.delete(l);
			}
		}
		for (UUID id : want) {
			PmTaskLabel l = new PmTaskLabel();
			l.setOrganizationId(org);
			l.setTaskId(t.getId());
			l.setLabelId(id);
			labels.save(l);
		}
		labels.flush();
	}

	private static List<UUID> cleanIds(List<UUID> ids, int max, String what) {
		if (ids == null) {
			return List.of();
		}
		List<UUID> out = ids.stream().filter(Objects::nonNull).distinct().toList();
		if (out.size() > max) {
			throw ApiException.badRequest("A task can have up to " + max + " " + what + ".");
		}
		return out;
	}

	private String namesOf(Collection<UUID> ids) {
		Map<UUID, String> names = support.names(ids);
		return ids.stream().map(id -> names.getOrDefault(id, "Former member")).collect(Collectors.joining(", "));
	}

	/** Moves a task to a status and keeps its finished time in step; returns the history line. */
	private String changeStatus(PmTask t, PmStatus target) {
		t.setStatusId(target.getId());
		if (target.isDone() && t.getCompletedAt() == null) {
			t.setCompletedAt(Instant.now());
		} else if (!target.isDone()) {
			t.setCompletedAt(null);
		}
		if (t.getParentId() == null) {
			t.setPosition(tasks.maxPosition(t.getProjectId(), target.getId()) + 1);
		}
		return "moved this to " + target.getName();
	}

	private static void setDates(PmTask t, LocalDate start, LocalDate due) {
		if (start != null && due != null && due.isBefore(start)) {
			throw ApiException.badRequest("The due date can't be before the start date.");
		}
		t.setStartDate(start);
		t.setDueDate(due);
	}

	static String priority(String value) {
		if (value == null || value.isBlank()) {
			return "NORMAL";
		}
		String v = value.trim().toUpperCase(Locale.ROOT);
		if (!PmSupport.PRIORITIES.contains(v)) {
			throw ApiException.badRequest("Priority must be low, normal, high, urgent or STAT.");
		}
		return v;
	}

	static String priorityLabel(String p) {
		return "STAT".equals(p) ? "STAT" : p.toLowerCase(Locale.ROOT);
	}

	/**
	 * Sets, keeps or clears the link to a patient or provider. A link the person can't see (their role
	 * can't open that module's page) is kept as it is, so editing other fields never removes it.
	 */
	private void applyLink(UserPrincipal p, PmTask t, String type, UUID id) {
		String current = t.getLinkType();
		if (current != null && !canLink(p, current)) {
			return;
		}
		String wanted = type == null || type.isBlank() || id == null ? null : type.trim().toUpperCase(Locale.ROOT);
		if (wanted == null) {
			t.setLinkType(null);
			t.setLinkId(null);
			t.setLinkLabel(null);
			return;
		}
		if (wanted.equals(current) && id.equals(t.getLinkId())) {
			return;
		}
		UUID org = p.organizationId();
		switch (wanted) {
			case "PATIENT" -> {
				if (!support.canLinkPatients(p)) {
					throw ApiException.forbidden("Linking a patient needs Patient Access and permission to patients.");
				}
				Patient pt = patients.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.badRequest("That patient wasn't found."));
				t.setLinkLabel(PmSupport.clean(patientName(pt), 200));
			}
			case "PROVIDER" -> {
				if (!support.canLinkProviders(p)) {
					throw ApiException.forbidden("Linking a provider needs the Operations module and access to providers.");
				}
				StaffMember s = staff.findByIdAndOrganizationId(id, org).filter(StaffMember::isProvider)
						.orElseThrow(() -> ApiException.badRequest("That provider wasn't found."));
				t.setLinkLabel(PmSupport.clean(join(s.getFirstName(), s.getLastName()), 200));
			}
			default -> throw ApiException.badRequest("A task can link to a patient or a provider.");
		}
		t.setLinkType(wanted);
		t.setLinkId(id);
	}

	private boolean canLink(UserPrincipal p, String type) {
		return "PATIENT".equals(type) ? support.canLinkPatients(p) : "PROVIDER".equals(type) && support.canLinkProviders(p);
	}

	private static String patientName(Patient pt) {
		if (pt.getFullName() != null && !pt.getFullName().isBlank()) {
			return pt.getFullName();
		}
		return join(pt.getFirstName(), pt.getLastName());
	}

	private static String join(String a, String b) {
		String s = ((a == null ? "" : a.trim()) + " " + (b == null ? "" : b.trim())).trim();
		return s.isEmpty() ? "Unnamed" : s;
	}

	void touch(PmTask t) {
		t.setUpdatedAt(Instant.now());
		tasks.save(t);
	}

	void log(UserPrincipal p, PmTask t, String text) {
		PmActivity a = new PmActivity();
		a.setOrganizationId(t.getOrganizationId());
		a.setProjectId(t.getProjectId());
		a.setTaskId(t.getId());
		a.setUserId(p.userId());
		a.setText(PmSupport.clean(text, 500));
		activity.save(a);
	}

	/** Sends an alert only to people who can see the project. */
	private void notifyVisible(UserPrincipal p, PmProject pr, Collection<UUID> to, PmAlertService.Alert a) {
		List<UUID> ok = to.stream().filter(Objects::nonNull).filter(u -> access.canSee(u, pr)).distinct().toList();
		if (!ok.isEmpty()) {
			alerts.notify(p.organizationId(), ok, p.userId(), a);
		}
	}

	private void alertAssigned(UserPrincipal p, PmTask t, PmProject project, Collection<UUID> to) {
		if (to.isEmpty()) {
			return;
		}
		boolean stat = "STAT".equals(t.getPriority());
		String due = t.getDueDate() == null ? "" : " Due " + DAY.format(t.getDueDate()) + ".";
		notifyVisible(p, project, to, PmAlertService.safeAlert(stat ? "STAT" : "ASSIGNED",
				(stat ? "STAT task for you: " : "New task for you: ") + t.getTitle(),
				support.name(p.userId()) + " gave you this task in " + project.getName() + "." + due, link(t), null, t));
	}

	/** STAT: goes to the project's leads (the supervisors) and the assignees, with a red flag and a sound. */
	private void alertStat(UserPrincipal p, PmTask t, PmProject project) {
		Set<UUID> to = new HashSet<>(access.leads(project));
		to.addAll(peopleOf(t.getId(), PmTaskPerson.ASSIGNEE));
		notifyVisible(p, project, to, PmAlertService.safeAlert("STAT", "STAT: " + t.getTitle(),
				support.name(p.userId()) + " marked this task STAT in " + project.getName() + ". It needs attention now.",
				link(t), null, t));
	}

	static String link(PmTask t) {
		return "/app/projects/" + t.getProjectId() + "?task=" + (t.getParentId() == null ? t.getId() : t.getParentId());
	}

	private static String nameOr(Map<UUID, String> names, UUID id) {
		return id == null ? null : names.getOrDefault(id, "Former member");
	}

	/** Assignees of many tasks (for reminders). */
	public Map<UUID, List<UUID>> assigneesOf(Collection<UUID> taskIds) {
		Map<UUID, List<UUID>> out = new HashMap<>();
		if (taskIds.isEmpty()) {
			return out;
		}
		people.findByTaskIdIn(taskIds).stream().filter(x -> PmTaskPerson.ASSIGNEE.equals(x.getKind()))
				.forEach(x -> out.computeIfAbsent(x.getTaskId(), k -> new ArrayList<>()).add(x.getUserId()));
		return out;
	}
}
