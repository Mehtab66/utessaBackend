package com.crm.crm_backend.projects.application;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.projects.api.PmDtos.ActivityView;
import com.crm.crm_backend.projects.api.PmDtos.BulkResult;
import com.crm.crm_backend.projects.api.PmDtos.Meta;
import com.crm.crm_backend.projects.api.PmDtos.ProjectBulkRequest;
import com.crm.crm_backend.projects.api.PmDtos.ProjectDetail;
import com.crm.crm_backend.projects.api.PmDtos.ProjectRequest;
import com.crm.crm_backend.projects.api.PmDtos.ProjectRow;
import com.crm.crm_backend.projects.api.PmDtos.SaveTemplateRequest;
import com.crm.crm_backend.projects.api.PmDtos.SettingsRequest;
import com.crm.crm_backend.projects.api.PmDtos.SettingsView;
import com.crm.crm_backend.projects.api.PmDtos.StatusItem;
import com.crm.crm_backend.projects.api.PmDtos.StatusView;
import com.crm.crm_backend.projects.api.PmDtos.StatusesRequest;
import com.crm.crm_backend.projects.api.PmDtos.TemplateView;
import com.crm.crm_backend.projects.domain.PmActivity;
import com.crm.crm_backend.projects.domain.PmCheck;
import com.crm.crm_backend.projects.domain.PmMilestone;
import com.crm.crm_backend.projects.domain.PmProject;
import com.crm.crm_backend.projects.domain.PmProjectMember;
import com.crm.crm_backend.projects.domain.PmSettings;
import com.crm.crm_backend.projects.domain.PmStatus;
import com.crm.crm_backend.projects.domain.PmTask;
import com.crm.crm_backend.projects.domain.PmTemplate;
import com.crm.crm_backend.projects.domain.PmTemplate.TemplateTask;
import com.crm.crm_backend.projects.infrastructure.PmActivityRepository;
import com.crm.crm_backend.projects.infrastructure.PmCheckRepository;
import com.crm.crm_backend.projects.infrastructure.PmMilestoneRepository;
import com.crm.crm_backend.projects.infrastructure.PmProjectMemberRepository;
import com.crm.crm_backend.projects.infrastructure.PmProjectRepository;
import com.crm.crm_backend.projects.infrastructure.PmSettingsRepository;
import com.crm.crm_backend.projects.infrastructure.PmStatusRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskRepository;
import com.crm.crm_backend.projects.infrastructure.PmTemplateRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** Projects, templates, statuses and settings. */
@Service
public class ProjectService {

	private static final int MAX_STATUSES = 10;
	private static final long MAX_BUDGET_CENTS = 100_000_000_000L;

	private final PmProjectRepository projects;
	private final PmTaskRepository tasks;
	private final PmStatusRepository statuses;
	private final PmCheckRepository checks;
	private final PmActivityRepository activity;
	private final PmTemplateRepository templates;
	private final PmSettingsRepository settingsRepo;
	private final PmMilestoneRepository milestones;
	private final PmProjectMemberRepository members;
	private final PmSupport support;
	private final PmAccess access;
	private final PmAuditLog audit;
	private final OptionService options;
	private final TaskService taskService;
	private final ProjectPartsService parts;
	private final PmAlertService alerts;

	public ProjectService(PmProjectRepository projects, PmTaskRepository tasks, PmStatusRepository statuses, PmCheckRepository checks,
			PmActivityRepository activity, PmTemplateRepository templates, PmSettingsRepository settingsRepo,
			PmMilestoneRepository milestones, PmProjectMemberRepository members, PmSupport support, PmAccess access, PmAuditLog audit,
			OptionService options, TaskService taskService, ProjectPartsService parts, PmAlertService alerts) {
		this.projects = projects;
		this.tasks = tasks;
		this.statuses = statuses;
		this.checks = checks;
		this.activity = activity;
		this.templates = templates;
		this.settingsRepo = settingsRepo;
		this.milestones = milestones;
		this.members = members;
		this.support = support;
		this.access = access;
		this.audit = audit;
		this.options = options;
		this.taskService = taskService;
		this.parts = parts;
		this.alerts = alerts;
	}

	/* ── Meta ───────────────────────────────────────────────────────── */

	@Transactional
	public Meta meta(UserPrincipal p) {
		support.require(p);
		UUID org = p.organizationId();
		return new Meta(support.isAdmin(p), support.canLinkPatients(p), support.canLinkProviders(p), support.canLinkVault(p),
				PmSupport.isPracticeOwner(p), statusViews(org), support.people(org), options.all(org));
	}

	/* ── Projects ───────────────────────────────────────────────────── */

	/** Every project this person can see, archived ones too (the page filters them). */
	@Transactional(readOnly = true)
	public List<ProjectRow> list(UserPrincipal p) {
		support.require(p);
		UUID org = p.organizationId();
		List<PmProject> all = projects.findByOrganizationIdOrderByCreatedAtDesc(org);
		Map<UUID, String> roles = access.roles(p, all);
		List<PmProject> rows = all.stream().filter(pr -> roles.containsKey(pr.getId())).toList();
		Set<UUID> ids = rows.stream().map(PmProject::getId).collect(Collectors.toSet());
		Map<UUID, List<PmTask>> byProject = tasks.findByOrganizationId(org).stream().filter(t -> ids.contains(t.getProjectId()))
				.collect(Collectors.groupingBy(PmTask::getProjectId));
		Map<UUID, List<PmMilestone>> ms = ids.isEmpty() ? Map.of()
				: milestones.findByProjectIdIn(ids).stream().collect(Collectors.groupingBy(PmMilestone::getProjectId));
		Map<UUID, String> names = support.names(rows.stream().map(PmProject::getOwnerUserId).toList());
		LocalDate today = support.today(org);
		return rows.stream().map(pr -> row(pr, roles.get(pr.getId()), byProject.getOrDefault(pr.getId(), List.of()),
				ms.getOrDefault(pr.getId(), List.of()), names, today)).toList();
	}

	@Transactional(readOnly = true)
	public ProjectDetail get(UserPrincipal p, UUID id) {
		support.require(p);
		UUID org = p.organizationId();
		PmProject pr = access.project(p, id);
		String role = access.role(p, pr);
		List<PmTask> list = tasks.findByProjectIdOrderByPositionAsc(pr.getId());
		List<PmMilestone> ms = milestones.findByProjectIdOrderByPositionAsc(pr.getId());
		List<PmActivity> history = activity.findTop30ByProjectIdOrderByCreatedAtDesc(pr.getId());
		Map<UUID, String> names = support.names(history.stream().map(PmActivity::getUserId).collect(Collectors.toSet()));
		Map<UUID, String> owner = support.names(java.util.Collections.singleton(pr.getOwnerUserId()));
		List<ActivityView> historyViews = history.stream()
				.map(a -> new ActivityView(a.getId(), a.getTaskId(), a.getUserId() == null ? null : names.getOrDefault(a.getUserId(), "Former member"),
						a.getText(), a.getCreatedAt()))
				.toList();
		LocalDate today = support.today(org);
		return new ProjectDetail(row(pr, role, list, ms, owner, today), statusViews(org, pr.getId()), taskService.views(p, list),
				parts.milestoneViews(ms, list, today), parts.memberViews(pr), historyViews);
	}

	@Transactional
	public ProjectDetail create(UserPrincipal p, ProjectRequest r) {
		support.requireAdmin(p);
		UUID org = p.organizationId();
		PmProject pr = new PmProject();
		pr.setOrganizationId(org);
		pr.setCreatedByUserId(p.userId());
		pr.setOwnerUserId(r.ownerUserId() == null ? p.userId() : r.ownerUserId());
		apply(org, pr, r);
		if (pr.getStartDate() == null && r.templateId() != null && !r.templateId().isBlank()) {
			pr.setStartDate(support.today(org));
		}
		projects.save(pr);
		addLead(pr, pr.getOwnerUserId());
		if (!p.userId().equals(pr.getOwnerUserId())) {
			// Whoever creates a private project for someone else keeps a way back in.
			addLead(pr, p.userId());
		}
		logProject(p, pr, "created this project");
		audit.record(p, "PROJECT_CREATED", pr, null, describe(pr));
		if (r.templateId() != null && !r.templateId().isBlank()) {
			addFromTemplate(p, pr, template(org, r.templateId()));
		}
		if (pr.getOwnerUserId() != null) {
			alerts.notify(org, List.of(pr.getOwnerUserId()), p.userId(), new PmAlertService.Alert("PROJECT_OWNER",
					"You own a new project: " + pr.getName(), support.name(p.userId()) + " made you the owner of this project.",
					"/app/projects/" + pr.getId(), null));
		}
		return get(p, pr.getId());
	}

	@Transactional
	public ProjectDetail update(UserPrincipal p, UUID id, ProjectRequest r) {
		support.require(p);
		UUID org = p.organizationId();
		PmProject pr = access.project(p, id);
		access.require(p, pr, PmAccess.LEAD, "Only the project lead or a manager can change this project.");
		UUID before = pr.getOwnerUserId();
		String was = describe(pr);
		if (r.ownerUserId() != null && !r.ownerUserId().equals(before)) {
			pr.setOwnerUserId(r.ownerUserId());
		}
		String statusBefore = pr.getStatus();
		String visibilityBefore = pr.getVisibility();
		apply(org, pr, r);
		projects.save(pr);
		if (!pr.getStatus().equals(statusBefore)) {
			logProject(p, pr, "set the project to " + projectStatusLabel(pr.getStatus()));
		}
		if (!pr.getVisibility().equals(visibilityBefore)) {
			logProject(p, pr, pr.isPrivate() ? "made this project private (members only)" : "opened this project to the whole team");
		}
		if (pr.getOwnerUserId() != null && !pr.getOwnerUserId().equals(before)) {
			addLead(pr, pr.getOwnerUserId());
			logProject(p, pr, "made " + support.name(pr.getOwnerUserId()) + " the owner");
			alerts.notify(org, List.of(pr.getOwnerUserId()), p.userId(), new PmAlertService.Alert("PROJECT_OWNER",
					"You now own the project " + pr.getName(), support.name(p.userId()) + " made you the owner of this project.",
					"/app/projects/" + pr.getId(), null));
		}
		String now = describe(pr);
		if (!now.equals(was)) {
			audit.record(p, "PROJECT_EDITED", pr, null, now);
		}
		return get(p, pr.getId());
	}

	/** Archive (read-only, hidden from My tasks and the calendar) or bring back. */
	@Transactional
	public ProjectDetail archive(UserPrincipal p, UUID id, boolean archived) {
		support.require(p);
		PmProject pr = access.project(p, id);
		access.require(p, pr, PmAccess.LEAD, "Only the project lead or a manager can archive this project.");
		setArchived(p, pr, archived);
		return get(p, pr.getId());
	}

	private boolean setArchived(UserPrincipal p, PmProject pr, boolean archived) {
		if (archived == pr.isArchived()) {
			return false;
		}
		pr.setStatus(archived ? "ARCHIVED" : "ACTIVE");
		pr.setArchivedAt(archived ? Instant.now() : null);
		projects.save(pr);
		logProject(p, pr, archived ? "archived this project" : "brought this project back from the archive");
		audit.record(p, archived ? "PROJECT_ARCHIVED" : "PROJECT_UNARCHIVED", pr, null, null);
		return true;
	}

	/** Puts the project and its tasks in the trash for 30 days. */
	@Transactional
	public void delete(UserPrincipal p, UUID id) {
		support.require(p);
		PmProject pr = access.project(p, id);
		access.require(p, pr, PmAccess.LEAD, "Only the project lead or a manager can delete this project.");
		trash(p, pr);
	}

	private void trash(UserPrincipal p, PmProject pr) {
		audit.record(p, "PROJECT_TRASHED", pr, null, "Moved to the trash");
		Instant now = Instant.now();
		pr.setDeletedAt(now);
		pr.setDeletedByUserId(p.userId());
		projects.save(pr);
		tasks.trashProjectTasks(pr.getId(), now, p.userId());
	}

	/** One change to many projects (from the selection bar on the projects page). */
	@Transactional
	public BulkResult bulk(UserPrincipal p, ProjectBulkRequest r) {
		support.require(p);
		List<UUID> ids = r == null || r.projectIds() == null ? List.of() : r.projectIds().stream().filter(Objects::nonNull).distinct().toList();
		if (ids.isEmpty()) {
			throw ApiException.badRequest("Pick at least one project.");
		}
		if (ids.size() > 100) {
			throw ApiException.badRequest("You can change up to 100 projects at once.");
		}
		String action = r.action() == null ? "" : r.action().trim().toUpperCase(Locale.ROOT);
		String status = null;
		if ("STATUS".equals(action)) {
			status = r.status() == null ? "" : r.status().trim().toUpperCase(Locale.ROOT);
			if (!PmSupport.PROJECT_STATUSES.contains(status)) {
				throw ApiException.badRequest("Pick a project status.");
			}
		} else if (!Set.of("ARCHIVE", "UNARCHIVE", "DELETE").contains(action)) {
			throw ApiException.badRequest("That change isn't available.");
		}
		int changed = 0;
		List<String> problems = new ArrayList<>();
		for (UUID id : ids) {
			PmProject pr;
			try {
				pr = access.project(p, id);
			} catch (ApiException e) {
				problems.add("A project wasn't found (it may have been deleted).");
				continue;
			}
			if (!PmAccess.atLeast(access.role(p, pr), PmAccess.LEAD)) {
				problems.add("\"" + pr.getName() + "\": only its lead or a manager can change it.");
				continue;
			}
			switch (action) {
				case "ARCHIVE" -> changed += setArchived(p, pr, true) ? 1 : 0;
				case "UNARCHIVE" -> changed += setArchived(p, pr, false) ? 1 : 0;
				case "DELETE" -> {
					trash(p, pr);
					changed++;
				}
				default -> {
					if (!status.equals(pr.getStatus())) {
						pr.setStatus(status);
						pr.setArchivedAt("ARCHIVED".equals(status) ? Instant.now() : null);
						projects.save(pr);
						logProject(p, pr, "set the project to " + projectStatusLabel(status));
						audit.record(p, "PROJECT_EDITED", pr, null, "Status: " + projectStatusLabel(status));
						changed++;
					}
				}
			}
		}
		return new BulkResult(changed, ids.size() - changed, problems.stream().limit(20).toList());
	}

	private void addLead(PmProject pr, UUID userId) {
		if (userId == null) {
			return;
		}
		PmProjectMember m = members.findByProjectIdAndUserId(pr.getId(), userId).orElseGet(() -> {
			PmProjectMember x = new PmProjectMember();
			x.setOrganizationId(pr.getOrganizationId());
			x.setProjectId(pr.getId());
			x.setUserId(userId);
			return x;
		});
		m.setRole(PmAccess.LEAD);
		members.save(m);
	}

	private void apply(UUID org, PmProject pr, ProjectRequest r) {
		pr.setName(PmSupport.required(r.name(), 200, "A project name"));
		pr.setDescription(PmSupport.clean(r.description(), 10000));
		support.requireAssignable(org, pr.getOwnerUserId());
		String status = r.status() == null || r.status().isBlank() ? (pr.getStatus() == null ? "ACTIVE" : pr.getStatus())
				: r.status().trim().toUpperCase(Locale.ROOT);
		if (!PmSupport.PROJECT_STATUSES.contains(status)) {
			throw ApiException.badRequest("Project status must be planned, active, on hold, completed or archived.");
		}
		if ("ARCHIVED".equals(status) != pr.isArchived()) {
			pr.setArchivedAt("ARCHIVED".equals(status) ? Instant.now() : null);
		}
		pr.setStatus(status);
		String priority = r.priority() == null || r.priority().isBlank() ? pr.getPriority() : r.priority().trim().toUpperCase(Locale.ROOT);
		if (!PmSupport.PROJECT_PRIORITIES.contains(priority)) {
			throw ApiException.badRequest("Project priority must be low, normal, high or urgent.");
		}
		pr.setPriority(priority);
		if (r.color() != null && !r.color().isBlank()) {
			String color = r.color().trim().toLowerCase(Locale.ROOT);
			pr.setColor(PmSupport.COLORS.contains(color) ? color : "blue");
		}
		pr.setCategoryId(options.check(org, OptionService.CATEGORY, r.categoryId()));
		pr.setDepartmentId(options.check(org, OptionService.DEPARTMENT, r.departmentId()));
		pr.setLocationId(options.check(org, OptionService.LOCATION, r.locationId()));
		if (r.budgetCents() != null && (r.budgetCents() < 0 || r.budgetCents() > MAX_BUDGET_CENTS)) {
			throw ApiException.badRequest("The budget must be between $0 and $1,000,000,000.");
		}
		pr.setBudgetCents(r.budgetCents());
		if (r.visibility() != null && !r.visibility().isBlank()) {
			String v = r.visibility().trim().toUpperCase(Locale.ROOT);
			if (!Set.of("OPEN", "PRIVATE").contains(v)) {
				throw ApiException.badRequest("A project is open to the team or private.");
			}
			pr.setVisibility(v);
		}
		if (r.startDate() != null && r.endDate() != null && r.endDate().isBefore(r.startDate())) {
			throw ApiException.badRequest("The due date can't be before the start date.");
		}
		pr.setStartDate(r.startDate());
		pr.setEndDate(r.endDate());
	}

	/** A short summary of the project's settings, for the audit trail. */
	private String describe(PmProject pr) {
		return "Name: " + pr.getName() + "; status: " + projectStatusLabel(pr.getStatus()) + "; priority: "
				+ pr.getPriority().toLowerCase(Locale.ROOT) + "; " + (pr.isPrivate() ? "private" : "open") + "; owner: "
				+ support.name(pr.getOwnerUserId()) + "; dates: " + pr.getStartDate() + " to " + pr.getEndDate() + "; budget: "
				+ (pr.getBudgetCents() == null ? "none" : String.format(Locale.US, "$%,.2f", pr.getBudgetCents() / 100.0));
	}

	ProjectRow row(PmProject pr, String role, List<PmTask> all, List<PmMilestone> ms, Map<UUID, String> names, LocalDate today) {
		List<PmTask> list = all.stream().filter(t -> t.getParentId() == null).toList();
		long done = list.stream().filter(t -> t.getCompletedAt() != null).count();
		long overdue = list.stream().filter(t -> t.getCompletedAt() == null && t.getDueDate() != null && t.getDueDate().isBefore(today)).count();
		long stat = all.stream().filter(t -> t.getCompletedAt() == null && "STAT".equals(t.getPriority())).count();
		long msDone = ms.stream().filter(m -> m.getDoneAt() != null).count();
		String owner = pr.getOwnerUserId() == null ? null : names.getOrDefault(pr.getOwnerUserId(), "Former member");
		boolean lead = PmAccess.atLeast(role, PmAccess.LEAD);
		return new ProjectRow(pr.getId(), pr.getName(), pr.getDescription(), pr.getOwnerUserId(), owner, pr.getStatus(), pr.getPriority(),
				pr.getColor(), pr.getCategoryId(), pr.getDepartmentId(), pr.getLocationId(), pr.getBudgetCents(), pr.getVisibility(),
				pr.getStartDate(), pr.getEndDate(), list.size(), done, overdue, stat, ms.size(), msDone, role, lead, lead,
				pr.getArchivedAt(), pr.getCreatedAt());
	}

	private void logProject(UserPrincipal p, PmProject pr, String text) {
		PmActivity a = new PmActivity();
		a.setOrganizationId(pr.getOrganizationId());
		a.setProjectId(pr.getId());
		a.setUserId(p.userId());
		a.setText(text);
		activity.save(a);
	}

	static String projectStatusLabel(String s) {
		return switch (s) {
			case "PLANNED" -> "planned";
			case "ON_HOLD" -> "on hold";
			case "COMPLETED" -> "completed";
			case "ARCHIVED" -> "archived";
			default -> "active";
		};
	}

	/* ── Templates ──────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<TemplateView> templates(UserPrincipal p) {
		support.require(p);
		List<TemplateView> out = new ArrayList<>(BuiltInTemplates.ALL);
		templates.findByOrganizationIdOrderByNameAsc(p.organizationId()).forEach(t -> out.add(view(t)));
		return out;
	}

	@Transactional
	public TemplateView saveAsTemplate(UserPrincipal p, UUID projectId, SaveTemplateRequest r) {
		support.requireAdmin(p);
		UUID org = p.organizationId();
		PmProject pr = access.project(p, projectId);
		Map<UUID, Integer> order = support.statuses(org).stream().collect(Collectors.toMap(PmStatus::getId, PmStatus::getPosition));
		List<PmTask> list = tasks.findByProjectIdOrderByPositionAsc(pr.getId()).stream()
				.filter(t -> t.getParentId() == null)
				.sorted(Comparator.comparing((PmTask t) -> order.getOrDefault(t.getStatusId(), 0)).thenComparing(PmTask::getPosition))
				.toList();
		if (list.isEmpty()) {
			throw ApiException.badRequest("Add some tasks before saving this project as a template.");
		}
		LocalDate base = pr.getStartDate();
		if (base == null) {
			base = list.stream().flatMap(t -> java.util.stream.Stream.of(t.getStartDate(), t.getDueDate()))
					.filter(Objects::nonNull).min(Comparator.naturalOrder())
					.orElse(LocalDate.ofInstant(pr.getCreatedAt(), support.zone(org)));
		}
		Map<UUID, List<PmCheck>> checkMap = checks.findByTaskIdIn(list.stream().map(PmTask::getId).toList()).stream()
				.collect(Collectors.groupingBy(PmCheck::getTaskId));
		List<TemplateTask> items = new ArrayList<>();
		for (PmTask t : list) {
			List<String> cl = checkMap.getOrDefault(t.getId(), List.of()).stream()
					.sorted(Comparator.comparingInt(PmCheck::getPosition)).map(PmCheck::getText).toList();
			items.add(new TemplateTask(t.getTitle(), t.getNotes(), days(base, t.getStartDate()), days(base, t.getDueDate()), t.getPriority(), cl));
		}
		PmTemplate tpl = new PmTemplate();
		tpl.setOrganizationId(org);
		tpl.setName(PmSupport.required(r == null ? null : r.name(), 200, "A template name"));
		tpl.setDescription(PmSupport.clean(r.description(), 2000));
		tpl.setTasks(items);
		tpl.setCreatedByUserId(p.userId());
		templates.save(tpl);
		return view(tpl);
	}

	@Transactional
	public void deleteTemplate(UserPrincipal p, String id) {
		support.requireAdmin(p);
		if (id.startsWith(BuiltInTemplates.PREFIX)) {
			throw ApiException.badRequest("Built-in templates can't be deleted.");
		}
		templates.delete(templates.findByIdAndOrganizationId(uuid(id), p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Template not found.")));
	}

	private TemplateView template(UUID org, String id) {
		if (id.startsWith(BuiltInTemplates.PREFIX)) {
			return BuiltInTemplates.find(id).orElseThrow(() -> ApiException.badRequest("That template doesn't exist."));
		}
		return templates.findByIdAndOrganizationId(uuid(id), org).map(this::view)
				.orElseThrow(() -> ApiException.badRequest("That template doesn't exist any more."));
	}

	private void addFromTemplate(UserPrincipal p, PmProject pr, TemplateView tpl) {
		UUID org = pr.getOrganizationId();
		PmStatus first = support.firstOpen(org);
		LocalDate base = pr.getStartDate();
		int position = 0;
		LocalDate last = null;
		for (TemplateTask item : tpl.tasks()) {
			PmTask t = new PmTask();
			t.setOrganizationId(org);
			t.setProjectId(pr.getId());
			t.setTitle(PmSupport.required(item.title(), 300, "A task name"));
			t.setNotes(PmSupport.clean(item.notes(), 10000));
			t.setStatusId(first.getId());
			t.setCompletedAt(first.isDone() ? Instant.now() : null);
			t.setStartDate(item.startDay() == null ? null : base.plusDays(item.startDay()));
			t.setDueDate(item.dueDay() == null ? null : base.plusDays(item.dueDay()));
			if (t.getStartDate() != null && t.getDueDate() != null && t.getDueDate().isBefore(t.getStartDate())) {
				t.setStartDate(t.getDueDate());
			}
			t.setPriority(item.priority() != null && PmSupport.PRIORITIES.contains(item.priority()) ? item.priority() : "NORMAL");
			t.setPosition(position++);
			t.setCreatedByUserId(p.userId());
			t.setReporterUserId(p.userId());
			tasks.save(t);
			if (t.getDueDate() != null && (last == null || t.getDueDate().isAfter(last))) {
				last = t.getDueDate();
			}
			int i = 0;
			for (String text : item.checklist() == null ? List.<String>of() : item.checklist()) {
				String clean = PmSupport.clean(text, 300);
				if (clean == null) {
					continue;
				}
				PmCheck c = new PmCheck();
				c.setOrganizationId(org);
				c.setTaskId(t.getId());
				c.setText(clean);
				c.setPosition(i++);
				checks.save(c);
			}
		}
		if (pr.getEndDate() == null && last != null) {
			pr.setEndDate(last);
			projects.save(pr);
		}
		logProject(p, pr, "added " + tpl.tasks().size() + " tasks from the template \"" + tpl.name() + "\"");
	}

	private TemplateView view(PmTemplate t) {
		return new TemplateView(t.getId().toString(), t.getName(), t.getDescription(), false, t.getTasks());
	}

	private static Integer days(LocalDate base, LocalDate day) {
		return day == null ? null : (int) Math.max(0, ChronoUnit.DAYS.between(base, day));
	}

	private static UUID uuid(String id) {
		try {
			return UUID.fromString(id.trim());
		} catch (Exception e) {
			throw ApiException.badRequest("That template doesn't exist.");
		}
	}

	/* ── Statuses ───────────────────────────────────────────────────── */

	List<StatusView> statusViews(UUID org) {
		return statusViews(org, null);
	}

	List<StatusView> statusViews(UUID org, UUID projectId) {
		List<PmStatus> list = projectId == null ? support.statuses(org) : support.statusesForProject(org, projectId);
		Map<UUID, Long> counts = tasks.findByStatusIdIn(list.stream().map(PmStatus::getId).toList()).stream()
				.collect(Collectors.groupingBy(PmTask::getStatusId, Collectors.counting()));
		return list.stream().map(s -> new StatusView(s.getId(), s.getName(), s.getTone(), s.getPosition(), s.isDone(),
				counts.getOrDefault(s.getId(), 0L))).toList();
	}

	@Transactional
	public List<StatusView> statuses(UserPrincipal p) {
		support.require(p);
		return statusViews(p.organizationId());
	}

	@Transactional
	public List<StatusView> projectStatuses(UserPrincipal p, UUID projectId) {
		support.require(p);
		PmProject pr = access.project(p, projectId);
		return statusViews(p.organizationId(), pr.getId());
	}

	/**
	 * Replaces this project's board columns. Pass an empty list to clear custom statuses and fall back
	 * to the practice defaults (open tasks keep their current status ids when possible).
	 */
	@Transactional
	public List<StatusView> saveProjectStatuses(UserPrincipal p, UUID projectId, StatusesRequest r) {
		support.require(p);
		UUID org = p.organizationId();
		PmProject pr = access.project(p, projectId);
		access.require(p, pr, PmAccess.LEAD, "Only a project lead can change this project's statuses.");
		List<StatusItem> items = r == null || r.statuses() == null ? List.of() : r.statuses();
		List<PmStatus> existing = new ArrayList<>(statuses.findByProject(org, projectId));
		if (items.isEmpty()) {
			PmStatus fallback = support.firstOpen(org);
			for (PmStatus gone : existing) {
				tasks.moveStatus(gone.getId(), fallback.getId());
				statuses.deleteById(gone.getId());
			}
			statuses.flush();
			return statusViews(org, projectId);
		}
		if (items.size() < 2) {
			throw ApiException.badRequest("Keep at least two statuses: one for open work and one for done.");
		}
		if (items.size() > MAX_STATUSES) {
			throw ApiException.badRequest("You can have up to " + MAX_STATUSES + " statuses.");
		}
		Set<String> seen = new HashSet<>();
		for (StatusItem i : items) {
			String name = PmSupport.required(i.name(), 40, "A status name");
			if (!seen.add(name.toLowerCase(Locale.ROOT))) {
				throw ApiException.badRequest("Two statuses are both called \"" + name + "\". Give each one its own name.");
			}
		}
		if (items.stream().noneMatch(i -> Boolean.TRUE.equals(i.done()))) {
			throw ApiException.badRequest("Mark at least one status as done, so finished tasks have somewhere to go.");
		}
		if (items.stream().allMatch(i -> Boolean.TRUE.equals(i.done()))) {
			throw ApiException.badRequest("Keep at least one status for work that isn't done yet.");
		}
		Map<UUID, PmStatus> byId = existing.stream().collect(Collectors.toMap(PmStatus::getId, Function.identity()));
		List<PmStatus> kept = new ArrayList<>();
		for (int i = 0; i < items.size(); i++) {
			StatusItem item = items.get(i);
			PmStatus s = item.id() != null ? byId.get(item.id()) : null;
			if (item.id() != null && s == null) {
				throw ApiException.badRequest("A status was changed by someone else. Reload the page and try again.");
			}
			if (s == null) {
				s = new PmStatus();
				s.setOrganizationId(org);
				s.setProjectId(projectId);
			}
			s.setName(PmSupport.clean(item.name(), 40));
			String tone = item.tone() == null ? "gray" : item.tone().trim().toLowerCase(Locale.ROOT);
			s.setTone(PmSupport.TONES.contains(tone) ? tone : "gray");
			s.setDone(Boolean.TRUE.equals(item.done()));
			s.setPosition(i);
			kept.add(statuses.save(s));
		}
		Set<UUID> keptIds = kept.stream().map(PmStatus::getId).collect(Collectors.toSet());
		PmStatus firstOpen = kept.stream().filter(s -> !s.isDone()).findFirst().orElseThrow();
		PmStatus firstDone = kept.stream().filter(PmStatus::isDone).findFirst().orElseThrow();
		statuses.flush();
		for (PmStatus gone : existing) {
			if (!keptIds.contains(gone.getId())) {
				tasks.moveStatus(gone.getId(), gone.isDone() ? firstDone.getId() : firstOpen.getId());
				statuses.deleteById(gone.getId());
			}
		}
		statuses.flush();
		return statusViews(org, projectId);
	}

	/**
	 * Saves the whole status list in order. Statuses left out are removed; their tasks move to the first
	 * remaining status of the same kind (open or done). Changing whether a status means "done" updates the
	 * finished time of its tasks.
	 */
	@Transactional
	public List<StatusView> saveStatuses(UserPrincipal p, StatusesRequest r) {
		support.requireAdmin(p);
		UUID org = p.organizationId();
		List<StatusItem> items = r == null || r.statuses() == null ? List.of() : r.statuses();
		if (items.size() < 2) {
			throw ApiException.badRequest("Keep at least two statuses: one for open work and one for done.");
		}
		if (items.size() > MAX_STATUSES) {
			throw ApiException.badRequest("You can have up to " + MAX_STATUSES + " statuses.");
		}
		Set<String> seen = new HashSet<>();
		for (StatusItem i : items) {
			String name = PmSupport.required(i.name(), 40, "A status name");
			if (!seen.add(name.toLowerCase(Locale.ROOT))) {
				throw ApiException.badRequest("Two statuses are both called \"" + name + "\". Give each one its own name.");
			}
		}
		if (items.stream().noneMatch(i -> Boolean.TRUE.equals(i.done()))) {
			throw ApiException.badRequest("Mark at least one status as done, so finished tasks have somewhere to go.");
		}
		if (items.stream().allMatch(i -> Boolean.TRUE.equals(i.done()))) {
			throw ApiException.badRequest("Keep at least one status for work that isn't done yet.");
		}
		Map<UUID, PmStatus> existing = support.statuses(org).stream().collect(Collectors.toMap(PmStatus::getId, Function.identity()));
		List<PmStatus> kept = new ArrayList<>();
		Map<UUID, Boolean> doneChanged = new HashMap<>();
		for (int i = 0; i < items.size(); i++) {
			StatusItem item = items.get(i);
			PmStatus s;
			if (item.id() != null) {
				s = existing.get(item.id());
				if (s == null) {
					throw ApiException.badRequest("A status was changed by someone else. Reload the page and try again.");
				}
			} else {
				s = new PmStatus();
				s.setOrganizationId(org);
				s.setProjectId(null);
			}
			boolean done = Boolean.TRUE.equals(item.done());
			if (s.getId() != null && s.isDone() != done) {
				doneChanged.put(s.getId(), done);
			}
			s.setName(PmSupport.clean(item.name(), 40));
			String tone = item.tone() == null ? "gray" : item.tone().trim().toLowerCase(Locale.ROOT);
			s.setTone(PmSupport.TONES.contains(tone) ? tone : "gray");
			s.setDone(done);
			s.setPosition(i);
			s.setProjectId(null);
			kept.add(statuses.save(s));
		}
		Set<UUID> keptIds = kept.stream().map(PmStatus::getId).collect(Collectors.toSet());
		PmStatus firstOpen = kept.stream().filter(s -> !s.isDone()).findFirst().orElseThrow();
		PmStatus firstDone = kept.stream().filter(PmStatus::isDone).findFirst().orElseThrow();
		statuses.flush();
		for (PmStatus gone : existing.values()) {
			if (!keptIds.contains(gone.getId())) {
				tasks.moveStatus(gone.getId(), gone.isDone() ? firstDone.getId() : firstOpen.getId());
				statuses.deleteById(gone.getId());
			}
		}
		statuses.flush();
		if (!doneChanged.isEmpty()) {
			Instant now = Instant.now();
			for (PmTask t : tasks.findByStatusIdIn(doneChanged.keySet())) {
				t.setCompletedAt(doneChanged.get(t.getStatusId()) ? (t.getCompletedAt() == null ? now : t.getCompletedAt()) : null);
				tasks.save(t);
			}
		}
		return statusViews(org);
	}

	/* ── Settings ───────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public SettingsView settings(UserPrincipal p) {
		support.require(p);
		PmSettings s = support.settings(p.organizationId());
		String autoName = s.getAutoProjectId() == null ? null
				: projects.findById(s.getAutoProjectId()).map(PmProject::getName).orElse(null);
		return new SettingsView(s.getTimezone(), s.isReminders(), s.getDueSoonDays(), s.isEmailAlerts(), s.isTextAlerts(),
				s.isAutoFromCrm(), s.isAutoFromOps(), s.getAutoProjectId(), autoName, s.getDefaultHourlyCents(),
				s.isDailySummaryEmail(), s.getDailySummaryHour(), s.isAiTaskSummaries(), s.isAiDeadlineWarnings(),
				support.isAdmin(p));
	}

	@Transactional
	public SettingsView saveSettings(UserPrincipal p, SettingsRequest r) {
		support.requireAdmin(p);
		UUID org = p.organizationId();
		PmSettings s = support.settings(org);
		if (r.timezone() != null) {
			try {
				s.setTimezone(ZoneId.of(r.timezone().trim()).getId());
			} catch (Exception e) {
				throw ApiException.badRequest("That time zone isn't valid.");
			}
		}
		if (r.reminders() != null) {
			s.setReminders(r.reminders());
		}
		if (r.dueSoonDays() != null) {
			if (r.dueSoonDays() < 0 || r.dueSoonDays() > 14) {
				throw ApiException.badRequest("\"Due soon\" must be between 0 and 14 days.");
			}
			s.setDueSoonDays(r.dueSoonDays());
		}
		if (r.emailAlerts() != null) {
			s.setEmailAlerts(r.emailAlerts());
		}
		if (r.textAlerts() != null) {
			s.setTextAlerts(r.textAlerts());
		}
		if (r.autoFromCrm() != null) {
			s.setAutoFromCrm(r.autoFromCrm());
		}
		if (r.autoFromOps() != null) {
			s.setAutoFromOps(r.autoFromOps());
		}
		if (r.autoProjectId() != null) {
			PmProject pr = projects.findByIdAndOrganizationId(r.autoProjectId(), org)
					.orElseThrow(() -> ApiException.badRequest("Pick a project that exists in this practice."));
			if (pr.isArchived()) {
				throw ApiException.badRequest("Pick an active project for automatic tasks.");
			}
			s.setAutoProjectId(pr.getId());
		}
		if (r.defaultHourlyCents() != null) {
			if (r.defaultHourlyCents() < 0 || r.defaultHourlyCents() > 10_000_00) {
				throw ApiException.badRequest("Hourly rate must be between $0 and $10,000.");
			}
			s.setDefaultHourlyCents(r.defaultHourlyCents() == 0 ? null : r.defaultHourlyCents());
		}
		if (r.dailySummaryEmail() != null) {
			s.setDailySummaryEmail(r.dailySummaryEmail());
		}
		if (r.dailySummaryHour() != null) {
			if (r.dailySummaryHour() < 0 || r.dailySummaryHour() > 23) {
				throw ApiException.badRequest("Daily summary hour must be between 0 and 23.");
			}
			s.setDailySummaryHour(r.dailySummaryHour());
		}
		if (r.aiTaskSummaries() != null) {
			s.setAiTaskSummaries(r.aiTaskSummaries());
		}
		if (r.aiDeadlineWarnings() != null) {
			s.setAiDeadlineWarnings(r.aiDeadlineWarnings());
		}
		settingsRepo.save(s);
		return settings(p);
	}
}
