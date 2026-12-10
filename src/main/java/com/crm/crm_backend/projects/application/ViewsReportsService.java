package com.crm.crm_backend.projects.application;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.projects.api.PmDtos.CalendarEvent;
import com.crm.crm_backend.projects.api.PmDtos.CustomFieldRequest;
import com.crm.crm_backend.projects.api.PmDtos.CustomFieldView;
import com.crm.crm_backend.projects.api.PmDtos.CustomValueRequest;
import com.crm.crm_backend.projects.api.PmDtos.CustomValueView;
import com.crm.crm_backend.projects.api.PmDtos.DashboardView;
import com.crm.crm_backend.projects.api.PmDtos.DepRequest;
import com.crm.crm_backend.projects.api.PmDtos.ProjectRow;
import com.crm.crm_backend.projects.api.PmDtos.Ref;
import com.crm.crm_backend.projects.api.PmDtos.ReportRow;
import com.crm.crm_backend.projects.api.PmDtos.SavedFilterRequest;
import com.crm.crm_backend.projects.api.PmDtos.SavedFilterView;
import com.crm.crm_backend.projects.api.PmDtos.TaskView;
import com.crm.crm_backend.projects.api.PmDtos.TimeEntryRequest;
import com.crm.crm_backend.projects.api.PmDtos.TimeEntryView;
import com.crm.crm_backend.projects.api.PmDtos.TimelineDep;
import com.crm.crm_backend.projects.api.PmDtos.TimelineTask;
import com.crm.crm_backend.projects.api.PmDtos.TimelineView;
import com.crm.crm_backend.projects.api.PmDtos.WorkloadPerson;
import com.crm.crm_backend.projects.api.PmDtos.WorkloadView;
import com.crm.crm_backend.projects.domain.PmCustomField;
import com.crm.crm_backend.projects.domain.PmCustomValue;
import com.crm.crm_backend.projects.domain.PmProject;
import com.crm.crm_backend.projects.domain.PmSavedFilter;
import com.crm.crm_backend.projects.domain.PmSettings;
import com.crm.crm_backend.projects.domain.PmTask;
import com.crm.crm_backend.projects.domain.PmTaskDep;
import com.crm.crm_backend.projects.domain.PmTaskPerson;
import com.crm.crm_backend.projects.domain.PmTimeEntry;
import com.crm.crm_backend.projects.infrastructure.PmCustomFieldRepository;
import com.crm.crm_backend.projects.infrastructure.PmCustomValueRepository;
import com.crm.crm_backend.projects.infrastructure.PmProjectRepository;
import com.crm.crm_backend.projects.infrastructure.PmSavedFilterRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskDepRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskPersonRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskRepository;
import com.crm.crm_backend.projects.infrastructure.PmTimeEntryRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** Phase 3 views: calendar, timeline, workload, filters, time, custom fields, dashboard and reports. */
@Service
public class ViewsReportsService {

	private static final Set<String> DEP_KINDS = Set.of("FS", "SS", "FF", "SF");
	private static final Set<String> FIELD_KINDS = Set.of("TEXT", "NUMBER", "DATE", "SELECT", "CHECKBOX");
	private static final Set<String> FILTER_SCOPES = Set.of("TASKS", "PROJECTS", "MINE");

	private final PmSupport support;
	private final PmAccess access;
	private final TaskService tasks;
	private final ProjectService projects;
	private final PmTaskRepository taskRepo;
	private final PmProjectRepository projectRepo;
	private final PmTaskDepRepository deps;
	private final PmSavedFilterRepository filters;
	private final PmTimeEntryRepository timeEntries;
	private final PmCustomFieldRepository fields;
	private final PmCustomValueRepository values;
	private final PmTaskPersonRepository people;
	private final PmAuditLog audit;

	public ViewsReportsService(PmSupport support, PmAccess access, TaskService tasks, ProjectService projects,
			PmTaskRepository taskRepo, PmProjectRepository projectRepo, PmTaskDepRepository deps, PmSavedFilterRepository filters,
			PmTimeEntryRepository timeEntries, PmCustomFieldRepository fields, PmCustomValueRepository values,
			PmTaskPersonRepository people, PmAuditLog audit) {
		this.support = support;
		this.access = access;
		this.tasks = tasks;
		this.projects = projects;
		this.taskRepo = taskRepo;
		this.projectRepo = projectRepo;
		this.deps = deps;
		this.filters = filters;
		this.timeEntries = timeEntries;
		this.fields = fields;
		this.values = values;
		this.people = people;
		this.audit = audit;
	}

	/* ── Calendar ───────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<CalendarEvent> calendar(UserPrincipal p, LocalDate from, LocalDate to) {
		support.require(p);
		if (from == null || to == null || to.isBefore(from)) {
			throw ApiException.badRequest("Pick a from and to date for the calendar.");
		}
		List<TaskView> rows = tasks.list(p, false, false, from, to);
		return rows.stream()
				.filter(t -> t.dueDate() != null)
				.map(t -> new CalendarEvent(t.id(), t.projectId(), t.projectName(), t.title(), t.dueDate(), t.priority(), t.done(),
						t.overdue(), t.clinical(), t.assignees()))
				.sorted(Comparator.comparing(CalendarEvent::dueDate).thenComparing(CalendarEvent::title))
				.toList();
	}

	/* ── Timeline / Gantt ───────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public TimelineView timeline(UserPrincipal p, UUID projectId) {
		support.require(p);
		PmProject pr = access.project(p, projectId);
		List<PmTask> list = taskRepo.findByProjectIdOrderByPositionAsc(pr.getId()).stream()
				.filter(t -> t.getParentId() == null).toList();
		List<TaskView> views = tasks.views(p, list);
		List<TimelineTask> timelineTasks = views.stream().map(t -> {
			int pct = t.done() ? 100 : (t.checksTotal() > 0 ? (int) Math.round(100.0 * t.checksDone() / t.checksTotal()) : 0);
			return new TimelineTask(t.id(), t.parentId(), t.title(), t.startDate(), t.dueDate(), t.done(), t.priority(), t.clinical(),
					t.assignees(), pct);
		}).toList();
		List<TimelineDep> depViews = deps.findByProjectId(pr.getId()).stream()
				.map(d -> new TimelineDep(d.getId(), d.getPredecessorId(), d.getSuccessorId(), d.getKind())).toList();
		return new TimelineView(pr.getId(), pr.getName(), pr.getStartDate(), pr.getEndDate(), pr.getBudgetCents(), timelineTasks,
				depViews);
	}

	@Transactional
	public TimelineView addDep(UserPrincipal p, UUID projectId, DepRequest r) {
		support.require(p);
		PmProject pr = access.project(p, projectId);
		access.require(p, pr, PmAccess.EDITOR, "Only editors and leads can set dependencies.");
		if (r.predecessorId() == null || r.successorId() == null) {
			throw ApiException.badRequest("Pick both tasks for the dependency.");
		}
		if (r.predecessorId().equals(r.successorId())) {
			throw ApiException.badRequest("A task can't depend on itself.");
		}
		PmTask pred = taskRepo.findByIdAndOrganizationId(r.predecessorId(), p.organizationId())
				.filter(t -> t.getProjectId().equals(projectId))
				.orElseThrow(() -> ApiException.badRequest("The first task wasn't found in this project."));
		PmTask succ = taskRepo.findByIdAndOrganizationId(r.successorId(), p.organizationId())
				.filter(t -> t.getProjectId().equals(projectId))
				.orElseThrow(() -> ApiException.badRequest("The second task wasn't found in this project."));
		if (deps.existsByPredecessorIdAndSuccessorId(pred.getId(), succ.getId())) {
			throw ApiException.conflict("That dependency already exists.");
		}
		if (wouldCycle(projectId, pred.getId(), succ.getId())) {
			throw ApiException.badRequest("That dependency would create a loop.");
		}
		String kind = r.kind() == null || r.kind().isBlank() ? "FS" : r.kind().trim().toUpperCase(Locale.ROOT);
		if (!DEP_KINDS.contains(kind)) {
			throw ApiException.badRequest("Dependency type must be FS, SS, FF or SF.");
		}
		PmTaskDep d = new PmTaskDep();
		d.setOrganizationId(p.organizationId());
		d.setProjectId(projectId);
		d.setPredecessorId(pred.getId());
		d.setSuccessorId(succ.getId());
		d.setKind(kind);
		deps.save(d);
		audit.record(p, "DEP_ADDED", pr, succ, pred.getTitle() + " → " + succ.getTitle());
		return timeline(p, projectId);
	}

	@Transactional
	public TimelineView removeDep(UserPrincipal p, UUID depId) {
		support.require(p);
		PmTaskDep d = deps.findByIdAndOrganizationId(depId, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Dependency not found."));
		PmProject pr = access.project(p, d.getProjectId());
		access.require(p, pr, PmAccess.EDITOR, "Only editors and leads can remove dependencies.");
		deps.delete(d);
		return timeline(p, pr.getId());
	}

	private boolean wouldCycle(UUID projectId, UUID pred, UUID succ) {
		Map<UUID, List<UUID>> graph = new HashMap<>();
		for (PmTaskDep d : deps.findByProjectId(projectId)) {
			graph.computeIfAbsent(d.getPredecessorId(), k -> new ArrayList<>()).add(d.getSuccessorId());
		}
		graph.computeIfAbsent(pred, k -> new ArrayList<>()).add(succ);
		Set<UUID> seen = new HashSet<>();
		java.util.ArrayDeque<UUID> q = new java.util.ArrayDeque<>();
		q.add(succ);
		while (!q.isEmpty()) {
			UUID cur = q.removeFirst();
			if (!seen.add(cur)) {
				continue;
			}
			if (cur.equals(pred)) {
				return true;
			}
			for (UUID next : graph.getOrDefault(cur, List.of())) {
				q.add(next);
			}
		}
		return false;
	}

	/* ── Workload ───────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public WorkloadView workload(UserPrincipal p, LocalDate from, LocalDate to) {
		support.require(p);
		UUID org = p.organizationId();
		LocalDate f = from == null ? support.today(org).withDayOfMonth(1) : from;
		LocalDate t = to == null ? f.plusMonths(1).minusDays(1) : to;
		PmSettings settings = support.settings(org);
		Integer rate = settings.getDefaultHourlyCents();
		Map<UUID, long[]> counts = new HashMap<>(); // open, overdue, stat
		LocalDate today = support.today(org);
		for (PmTask task : taskRepo.findByOrganizationId(org)) {
			if (task.getCompletedAt() != null || task.getParentId() != null) {
				continue;
			}
			PmProject pr = projectRepo.findById(task.getProjectId()).orElse(null);
			if (pr == null || pr.isArchived()) {
				continue;
			}
			for (UUID u : people.findByTaskId(task.getId()).stream().filter(x -> PmTaskPerson.ASSIGNEE.equals(x.getKind()))
					.map(PmTaskPerson::getUserId).toList()) {
				long[] c = counts.computeIfAbsent(u, k -> new long[3]);
				c[0]++;
				if (task.getDueDate() != null && task.getDueDate().isBefore(today)) {
					c[1]++;
				}
				if ("STAT".equals(task.getPriority())) {
					c[2]++;
				}
			}
		}
		Map<UUID, Integer> logged = new HashMap<>();
		for (Object[] row : timeEntries.sumByUser(org, f, t)) {
			logged.put((UUID) row[0], ((Number) row[1]).intValue());
		}
		Set<UUID> all = new HashSet<>();
		all.addAll(counts.keySet());
		all.addAll(logged.keySet());
		Map<UUID, String> names = support.names(all);
		List<WorkloadPerson> peopleViews = new ArrayList<>();
		for (UUID u : all) {
			long[] c = counts.getOrDefault(u, new long[3]);
			int mins = logged.getOrDefault(u, 0);
			Long est = rate == null ? null : (long) Math.round(mins / 60.0 * rate);
			peopleViews.add(new WorkloadPerson(u, names.getOrDefault(u, "Former member"), c[0], c[1], c[2], mins, est));
		}
		peopleViews.sort(Comparator.comparing(WorkloadPerson::name, String.CASE_INSENSITIVE_ORDER));
		return new WorkloadView(f, t, peopleViews);
	}

	/* ── Saved filters ──────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<SavedFilterView> listFilters(UserPrincipal p) {
		support.require(p);
		return filters.findVisible(p.organizationId(), p.userId()).stream().map(f -> viewFilter(p, f)).toList();
	}

	@Transactional
	public SavedFilterView saveFilter(UserPrincipal p, UUID id, SavedFilterRequest r) {
		support.require(p);
		UUID org = p.organizationId();
		PmSavedFilter f = id == null ? new PmSavedFilter()
				: filters.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Saved filter not found."));
		if (id != null && !p.userId().equals(f.getUserId()) && !support.isAdmin(p)) {
			throw ApiException.forbidden("You can only edit your own filters.");
		}
		if (id == null) {
			f.setOrganizationId(org);
			f.setUserId(p.userId());
		}
		f.setName(PmSupport.required(r.name(), 80, "A filter name"));
		String scope = r.scope() == null ? "TASKS" : r.scope().trim().toUpperCase(Locale.ROOT);
		if (!FILTER_SCOPES.contains(scope)) {
			throw ApiException.badRequest("Scope must be tasks, projects or mine.");
		}
		f.setScope(scope);
		if (r.projectId() != null) {
			access.project(p, r.projectId());
		}
		f.setProjectId(r.projectId());
		f.setQueryJson(r.queryJson() == null || r.queryJson().isBlank() ? "{}" : PmSupport.clean(r.queryJson(), 8000));
		f.setShared(Boolean.TRUE.equals(r.shared()));
		filters.save(f);
		return viewFilter(p, f);
	}

	@Transactional
	public void deleteFilter(UserPrincipal p, UUID id) {
		support.require(p);
		PmSavedFilter f = filters.findByIdAndOrganizationId(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Saved filter not found."));
		if (!p.userId().equals(f.getUserId()) && !support.isAdmin(p)) {
			throw ApiException.forbidden("You can only delete your own filters.");
		}
		filters.delete(f);
	}

	private SavedFilterView viewFilter(UserPrincipal p, PmSavedFilter f) {
		return new SavedFilterView(f.getId(), f.getName(), f.getScope(), f.getProjectId(), f.getQueryJson(), f.isShared(),
				p.userId().equals(f.getUserId()), f.getCreatedAt());
	}

	/* ── Time tracking ──────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<TimeEntryView> timeForTask(UserPrincipal p, UUID taskId) {
		support.require(p);
		PmTask t = taskRepo.findByIdAndOrganizationId(taskId, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Task not found."));
		access.project(p, t.getProjectId());
		return timeEntries.findByTaskIdOrderByWorkDateDesc(taskId).stream().map(e -> viewTime(p, e, t)).toList();
	}

	@Transactional
	public TimeEntryView addTime(UserPrincipal p, TimeEntryRequest r) {
		support.require(p);
		if (r.taskId() == null) {
			throw ApiException.badRequest("Pick a task.");
		}
		PmTask t = taskRepo.findByIdAndOrganizationId(r.taskId(), p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Task not found."));
		PmProject pr = access.project(p, t.getProjectId());
		access.require(p, pr, PmAccess.MEMBER, "Viewers can't log time.");
		int minutes = r.minutes() == null ? 0 : r.minutes();
		if (minutes < 1 || minutes > 24 * 60) {
			throw ApiException.badRequest("Minutes must be between 1 and 1440.");
		}
		PmTimeEntry e = new PmTimeEntry();
		e.setOrganizationId(p.organizationId());
		e.setProjectId(pr.getId());
		e.setTaskId(t.getId());
		e.setUserId(p.userId());
		e.setWorkDate(r.workDate() == null ? support.today(p.organizationId()) : r.workDate());
		e.setMinutes(minutes);
		e.setNote(PmSupport.clean(r.note(), 500));
		e.setBillable(r.billable() == null || r.billable());
		timeEntries.save(e);
		audit.record(p, "TIME_LOGGED", pr, t, minutes + " minutes");
		return viewTime(p, e, t);
	}

	@Transactional
	public void deleteTime(UserPrincipal p, UUID id) {
		support.require(p);
		PmTimeEntry e = timeEntries.findByIdAndOrganizationId(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Time entry not found."));
		if (!p.userId().equals(e.getUserId()) && !support.isAdmin(p)) {
			throw ApiException.forbidden("You can only delete your own time entries.");
		}
		timeEntries.delete(e);
	}

	private TimeEntryView viewTime(UserPrincipal p, PmTimeEntry e, PmTask t) {
		PmProject pr = projectRepo.findById(e.getProjectId()).orElse(null);
		return new TimeEntryView(e.getId(), e.getProjectId(), pr == null ? null : pr.getName(), e.getTaskId(), t.getTitle(),
				e.getUserId(), support.name(e.getUserId()), e.getWorkDate(), e.getMinutes(), e.getNote(), e.isBillable(),
				e.getCreatedAt(), p.userId().equals(e.getUserId()) || support.isAdmin(p));
	}

	/* ── Custom fields ──────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<CustomFieldView> listFields(UserPrincipal p) {
		support.require(p);
		return fields.findByOrganizationIdOrderByPositionAsc(p.organizationId()).stream().map(this::viewField).toList();
	}

	@Transactional
	public CustomFieldView saveField(UserPrincipal p, UUID id, CustomFieldRequest r) {
		support.requireAdmin(p);
		UUID org = p.organizationId();
		PmCustomField f = id == null ? new PmCustomField()
				: fields.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Custom field not found."));
		String key = r.fieldKey() == null ? slug(r.name()) : r.fieldKey().trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]+", "_");
		if (key.isBlank() || key.length() > 40) {
			throw ApiException.badRequest("Field key must be 1–40 letters, numbers or underscores.");
		}
		if (id == null) {
			if (fields.existsByOrganizationIdAndFieldKeyIgnoreCase(org, key)) {
				throw ApiException.conflict("A field with that key already exists.");
			}
			f.setOrganizationId(org);
			f.setFieldKey(key);
			f.setPosition(fields.findByOrganizationIdOrderByPositionAsc(org).size());
		}
		f.setName(PmSupport.required(r.name(), 80, "A field name"));
		String kind = r.kind() == null ? null : r.kind().trim().toUpperCase(Locale.ROOT);
		if (kind == null || !FIELD_KINDS.contains(kind)) {
			throw ApiException.badRequest("Kind must be text, number, date, select or checkbox.");
		}
		f.setKind(kind);
		f.setOptionsJson(PmSupport.clean(r.optionsJson(), 4000));
		String applies = r.appliesTo() == null ? "TASK" : r.appliesTo().trim().toUpperCase(Locale.ROOT);
		if (!Set.of("TASK", "PROJECT").contains(applies)) {
			throw ApiException.badRequest("Applies to must be task or project.");
		}
		f.setAppliesTo(applies);
		f.setRequired(Boolean.TRUE.equals(r.required()));
		f.setActive(r.active() == null || r.active());
		fields.save(f);
		return viewField(f);
	}

	@Transactional
	public void deleteField(UserPrincipal p, UUID id) {
		support.requireAdmin(p);
		PmCustomField f = fields.findByIdAndOrganizationId(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Custom field not found."));
		values.deleteByFieldId(f.getId());
		fields.delete(f);
	}

	@Transactional(readOnly = true)
	public List<CustomValueView> valuesFor(UserPrincipal p, String entityType, UUID entityId) {
		support.require(p);
		String type = entityType.trim().toUpperCase(Locale.ROOT);
		if ("TASK".equals(type)) {
			PmTask t = taskRepo.findByIdAndOrganizationId(entityId, p.organizationId())
					.orElseThrow(() -> ApiException.notFound("Task not found."));
			access.project(p, t.getProjectId());
		} else if ("PROJECT".equals(type)) {
			access.project(p, entityId);
		} else {
			throw ApiException.badRequest("Entity must be task or project.");
		}
		Map<UUID, PmCustomField> byId = fields.findByOrganizationIdAndAppliesToAndActiveTrueOrderByPositionAsc(p.organizationId(), type)
				.stream().collect(Collectors.toMap(PmCustomField::getId, x -> x));
		Map<UUID, PmCustomValue> have = values.findByEntityTypeAndEntityId(type, entityId).stream()
				.collect(Collectors.toMap(PmCustomValue::getFieldId, x -> x, (a, b) -> a));
		List<CustomValueView> out = new ArrayList<>();
		for (PmCustomField f : byId.values()) {
			PmCustomValue v = have.get(f.getId());
			out.add(new CustomValueView(f.getId(), f.getFieldKey(), f.getName(), f.getKind(),
					v == null ? null : v.getValueText(), v == null ? null : v.getValueNumber(),
					v == null ? null : v.getValueDate(), v == null ? null : v.getValueBool()));
		}
		return out;
	}

	@Transactional
	public List<CustomValueView> saveValues(UserPrincipal p, String entityType, UUID entityId, List<CustomValueRequest> body) {
		support.require(p);
		String type = entityType.trim().toUpperCase(Locale.ROOT);
		UUID org = p.organizationId();
		if ("TASK".equals(type)) {
			PmTask t = taskRepo.findByIdAndOrganizationId(entityId, org).orElseThrow(() -> ApiException.notFound("Task not found."));
			PmProject pr = access.project(p, t.getProjectId());
			access.require(p, pr, PmAccess.MEMBER, "Viewers can't edit custom fields.");
		} else if ("PROJECT".equals(type)) {
			PmProject pr = access.project(p, entityId);
			access.require(p, pr, PmAccess.EDITOR, "Only editors and leads can edit project fields.");
		} else {
			throw ApiException.badRequest("Entity must be task or project.");
		}
		if (body == null) {
			return valuesFor(p, type, entityId);
		}
		for (CustomValueRequest r : body) {
			if (r.fieldId() == null) {
				continue;
			}
			PmCustomField f = fields.findByIdAndOrganizationId(r.fieldId(), org)
					.orElseThrow(() -> ApiException.badRequest("Unknown custom field."));
			if (!type.equals(f.getAppliesTo()) || !f.isActive()) {
				continue;
			}
			PmCustomValue v = values.findByFieldIdAndEntityTypeAndEntityId(f.getId(), type, entityId).orElseGet(() -> {
				PmCustomValue n = new PmCustomValue();
				n.setOrganizationId(org);
				n.setFieldId(f.getId());
				n.setEntityType(type);
				n.setEntityId(entityId);
				return n;
			});
			v.setValueText(null);
			v.setValueNumber(null);
			v.setValueDate(null);
			v.setValueBool(null);
			switch (f.getKind()) {
				case "TEXT", "SELECT" -> v.setValueText(PmSupport.clean(r.text(), 2000));
				case "NUMBER" -> v.setValueNumber(r.number());
				case "DATE" -> v.setValueDate(r.date());
				case "CHECKBOX" -> v.setValueBool(Boolean.TRUE.equals(r.bool()));
				default -> {
				}
			}
			values.save(v);
		}
		return valuesFor(p, type, entityId);
	}

	private CustomFieldView viewField(PmCustomField f) {
		return new CustomFieldView(f.getId(), f.getName(), f.getFieldKey(), f.getKind(), f.getOptionsJson(), f.getAppliesTo(),
				f.isRequired(), f.getPosition(), f.isActive());
	}

	private static String slug(String name) {
		if (name == null) {
			return "field";
		}
		String s = name.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_");
		return s.isBlank() ? "field" : s.substring(0, Math.min(40, s.length()));
	}

	/* ── Dashboard / reports ────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public DashboardView dashboard(UserPrincipal p) {
		support.require(p);
		List<ProjectRow> all = projects.list(p);
		LocalDate today = support.today(p.organizationId());
		LocalDate weekEnd = today.plusDays(7);
		long active = all.stream().filter(x -> "ACTIVE".equals(x.status())).count();
		long onHold = all.stream().filter(x -> "ON_HOLD".equals(x.status())).count();
		long open = all.stream().mapToLong(x -> x.totalTasks() - x.doneTasks()).sum();
		long overdue = all.stream().mapToLong(ProjectRow::overdueTasks).sum();
		long stat = all.stream().mapToLong(ProjectRow::statTasks).sum();
		List<TaskView> dueSoon = tasks.list(p, false, true, today, weekEnd);
		int logged = timeEntries.findByOrganizationIdAndWorkDateBetween(p.organizationId(), today.minusDays(today.getDayOfWeek().getValue() - 1L), today)
				.stream().mapToInt(PmTimeEntry::getMinutes).sum();
		long budget = all.stream().map(ProjectRow::budgetCents).filter(Objects::nonNull).mapToLong(Long::longValue).sum();
		Integer rate = support.settings(p.organizationId()).getDefaultHourlyCents();
		Long cost = rate == null ? null : (long) Math.round(logged / 60.0 * rate);
		List<ProjectRow> atRisk = all.stream()
				.filter(x -> x.overdueTasks() > 0 || x.statTasks() > 0)
				.sorted(Comparator.comparingLong(ProjectRow::overdueTasks).reversed())
				.limit(8).toList();
		return new DashboardView(active, onHold, open, overdue, stat, dueSoon.size(), logged, budget == 0 ? null : budget, cost,
				atRisk);
	}

	@Transactional(readOnly = true)
	public List<ReportRow> reportByProject(UserPrincipal p) {
		support.require(p);
		List<ProjectRow> all = projects.list(p);
		LocalDate from = support.today(p.organizationId()).withDayOfMonth(1);
		LocalDate to = from.plusMonths(1).minusDays(1);
		Map<UUID, Integer> mins = new HashMap<>();
		for (PmTimeEntry e : timeEntries.findByOrganizationIdAndWorkDateBetween(p.organizationId(), from, to)) {
			mins.merge(e.getProjectId(), e.getMinutes(), Integer::sum);
		}
		return all.stream()
				.map(pr -> new ReportRow(pr.name(), pr.totalTasks() - pr.doneTasks(), pr.doneTasks(), pr.overdueTasks(),
						mins.getOrDefault(pr.id(), 0), pr.budgetCents()))
				.toList();
	}

	private Map<UUID, Integer> sumMinutes(List<UUID> taskIds) {
		Map<UUID, Integer> out = new HashMap<>();
		if (taskIds.isEmpty()) {
			return out;
		}
		for (Object[] row : timeEntries.sumMinutesByTaskIds(taskIds)) {
			out.put((UUID) row[0], ((Number) row[1]).intValue());
		}
		return out;
	}
}
