package com.crm.crm_backend.projects.application;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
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

import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.projects.api.PmDtos.ChecklistRunItemRequest;
import com.crm.crm_backend.projects.api.PmDtos.ChecklistRunItemView;
import com.crm.crm_backend.projects.api.PmDtos.ChecklistRunView;
import com.crm.crm_backend.projects.api.PmDtos.ChecklistTemplateItemRequest;
import com.crm.crm_backend.projects.api.PmDtos.ChecklistTemplateItemView;
import com.crm.crm_backend.projects.api.PmDtos.ChecklistTemplateRequest;
import com.crm.crm_backend.projects.api.PmDtos.ChecklistTemplateView;
import com.crm.crm_backend.projects.api.PmDtos.ComplianceItemRequest;
import com.crm.crm_backend.projects.api.PmDtos.ComplianceItemView;
import com.crm.crm_backend.projects.api.PmDtos.HandoverRequest;
import com.crm.crm_backend.projects.api.PmDtos.HandoverTaskView;
import com.crm.crm_backend.projects.api.PmDtos.HandoverView;
import com.crm.crm_backend.projects.api.PmDtos.RecurrenceRequest;
import com.crm.crm_backend.projects.api.PmDtos.RecurrenceView;
import com.crm.crm_backend.projects.api.PmDtos.SlaPolicyRequest;
import com.crm.crm_backend.projects.api.PmDtos.SlaPolicyView;
import com.crm.crm_backend.projects.domain.PmChecklistRun;
import com.crm.crm_backend.projects.domain.PmChecklistRunItem;
import com.crm.crm_backend.projects.domain.PmChecklistTemplate;
import com.crm.crm_backend.projects.domain.PmChecklistTemplateItem;
import com.crm.crm_backend.projects.domain.PmComplianceItem;
import com.crm.crm_backend.projects.domain.PmHandover;
import com.crm.crm_backend.projects.domain.PmHandoverTask;
import com.crm.crm_backend.projects.domain.PmProject;
import com.crm.crm_backend.projects.domain.PmQueue;
import com.crm.crm_backend.projects.domain.PmRecurrence;
import com.crm.crm_backend.projects.domain.PmSettings;
import com.crm.crm_backend.projects.domain.PmSlaPolicy;
import com.crm.crm_backend.projects.domain.PmStatus;
import com.crm.crm_backend.projects.domain.PmTask;
import com.crm.crm_backend.projects.domain.PmTaskPerson;
import com.crm.crm_backend.projects.infrastructure.PmChecklistRunItemRepository;
import com.crm.crm_backend.projects.infrastructure.PmChecklistRunRepository;
import com.crm.crm_backend.projects.infrastructure.PmChecklistTemplateItemRepository;
import com.crm.crm_backend.projects.infrastructure.PmChecklistTemplateRepository;
import com.crm.crm_backend.projects.infrastructure.PmComplianceItemRepository;
import com.crm.crm_backend.projects.infrastructure.PmHandoverRepository;
import com.crm.crm_backend.projects.infrastructure.PmHandoverTaskRepository;
import com.crm.crm_backend.projects.infrastructure.PmProjectRepository;
import com.crm.crm_backend.projects.infrastructure.PmQueueRepository;
import com.crm.crm_backend.projects.infrastructure.PmRecurrenceRepository;
import com.crm.crm_backend.projects.infrastructure.PmSlaPolicyRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskPersonRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Phase 2 healthcare ops: SLA policies, recurring tasks, daily checklists, shift handovers,
 * and the compliance calendar. Queues live in {@link QueueService}.
 */
@Service
public class HealthcareOpsService {

	private static final Set<String> CADENCES = Set.of("ONCE", "MONTHLY", "QUARTERLY", "YEARLY");
	private static final Set<String> FREQS = Set.of("DAILY", "WEEKLY", "MONTHLY");

	private final PmSlaPolicyRepository slaPolicies;
	private final PmQueueRepository queues;
	private final PmRecurrenceRepository recurrences;
	private final PmChecklistTemplateRepository templates;
	private final PmChecklistTemplateItemRepository templateItems;
	private final PmChecklistRunRepository runs;
	private final PmChecklistRunItemRepository runItems;
	private final PmHandoverRepository handovers;
	private final PmHandoverTaskRepository handoverTasks;
	private final PmComplianceItemRepository compliance;
	private final PmProjectRepository projects;
	private final PmTaskRepository tasks;
	private final PmTaskPersonRepository people;
	private final PmSupport support;
	private final PmAccess access;
	private final PmSla sla;
	private final QueueService queueService;
	private final OptionService options;
	private final PmAlertService alerts;
	private final PmAuditLog audit;

	public HealthcareOpsService(PmSlaPolicyRepository slaPolicies, PmQueueRepository queues, PmRecurrenceRepository recurrences,
			PmChecklistTemplateRepository templates, PmChecklistTemplateItemRepository templateItems, PmChecklistRunRepository runs,
			PmChecklistRunItemRepository runItems, PmHandoverRepository handovers, PmHandoverTaskRepository handoverTasks,
			PmComplianceItemRepository compliance, PmProjectRepository projects, PmTaskRepository tasks,
			PmTaskPersonRepository people, PmSupport support, PmAccess access, PmSla sla, QueueService queueService,
			OptionService options, PmAlertService alerts, PmAuditLog audit) {
		this.slaPolicies = slaPolicies;
		this.queues = queues;
		this.recurrences = recurrences;
		this.templates = templates;
		this.templateItems = templateItems;
		this.runs = runs;
		this.runItems = runItems;
		this.handovers = handovers;
		this.handoverTasks = handoverTasks;
		this.compliance = compliance;
		this.projects = projects;
		this.tasks = tasks;
		this.people = people;
		this.support = support;
		this.access = access;
		this.sla = sla;
		this.queueService = queueService;
		this.options = options;
		this.alerts = alerts;
		this.audit = audit;
	}

	/* ── SLA policies ───────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<SlaPolicyView> listSla(UserPrincipal p) {
		support.require(p);
		return viewsSla(p.organizationId());
	}

	@Transactional
	public SlaPolicyView saveSla(UserPrincipal p, UUID id, SlaPolicyRequest r) {
		support.requireAdmin(p);
		UUID org = p.organizationId();
		PmSlaPolicy row = id == null ? new PmSlaPolicy() : slaPolicies.findByIdAndOrganizationId(id, org)
				.orElseThrow(() -> ApiException.notFound("SLA policy not found."));
		if (id == null) {
			row.setOrganizationId(org);
			row.setPosition(slaPolicies.findByOrganizationIdOrderByPositionAsc(org).size());
		}
		row.setName(PmSupport.required(r.name(), 120, "An SLA name"));
		row.setMatchPriority(PmSla.priorityOrNull(r.matchPriority()));
		row.setMatchClinical(r.matchClinical());
		int hours = r.completeHours() == null ? 24 : r.completeHours();
		if (hours < 1 || hours > 720) {
			throw ApiException.badRequest("Complete hours must be between 1 and 720.");
		}
		row.setCompleteHours(hours);
		int warn = r.warnHoursBefore() == null ? Math.min(2, hours - 1) : r.warnHoursBefore();
		if (warn < 0 || warn >= hours) {
			throw ApiException.badRequest("Warn hours must be less than the complete window.");
		}
		row.setWarnHoursBefore(warn);
		if (r.escalateQueueId() != null) {
			queueService.require(org, r.escalateQueueId());
		}
		row.setEscalateQueueId(r.escalateQueueId());
		row.setEscalateRoleKey(r.escalateRoleKey() == null || r.escalateRoleKey().isBlank() ? null
				: r.escalateRoleKey().trim().toUpperCase(Locale.ROOT));
		row.setActive(r.active() == null || r.active());
		slaPolicies.save(row);
		return viewsSla(org).stream().filter(x -> x.id().equals(row.getId())).findFirst().orElseThrow();
	}

	@Transactional
	public void deleteSla(UserPrincipal p, UUID id) {
		support.requireAdmin(p);
		PmSlaPolicy row = slaPolicies.findByIdAndOrganizationId(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("SLA policy not found."));
		tasks.clearSlaPolicy(id);
		slaPolicies.delete(row);
	}

	private List<SlaPolicyView> viewsSla(UUID org) {
		Map<UUID, String> qNames = queues.findByOrganizationIdOrderByPositionAsc(org).stream()
				.collect(Collectors.toMap(PmQueue::getId, PmQueue::getName));
		return slaPolicies.findByOrganizationIdOrderByPositionAsc(org).stream()
				.map(s -> new SlaPolicyView(s.getId(), s.getName(), s.getMatchPriority(), s.getMatchClinical(), s.getCompleteHours(),
						s.getWarnHoursBefore(), s.getEscalateQueueId(),
						s.getEscalateQueueId() == null ? null : qNames.get(s.getEscalateQueueId()), s.getEscalateRoleKey(),
						s.isActive(), s.getPosition()))
				.toList();
	}

	@Transactional
	public int runSlaForAll() {
		int n = 0;
		for (UUID org : tasks.findOpenWithSla().stream().map(PmTask::getOrganizationId).distinct().toList()) {
			n += runSla(org);
		}
		return n;
	}

	@Transactional
	public int ensureDailyRuns() {
		int n = 0;
		for (UUID org : templates.findAll().stream().filter(PmChecklistTemplate::isActive)
				.map(PmChecklistTemplate::getOrganizationId).distinct().toList()) {
			n += ensureRunsForOrg(org, support.today(org));
		}
		return n;
	}

	/** Warn / breach / escalate open SLA tasks for one practice. */
	@Transactional
	public int runSla(UUID org) {
		if (!support.moduleOn(org, BillingModule.PROJECTS)) {
			return 0;
		}
		Instant now = Instant.now();
		int n = 0;
		Map<UUID, PmSlaPolicy> byId = slaPolicies.findByOrganizationIdOrderByPositionAsc(org).stream()
				.collect(Collectors.toMap(PmSlaPolicy::getId, Function.identity()));
		Map<UUID, PmProject> projectsById = projects.findByOrganizationIdOrderByCreatedAtDesc(org).stream()
				.collect(Collectors.toMap(PmProject::getId, Function.identity()));
		for (PmTask t : tasks.findOpenWithSla()) {
			if (!org.equals(t.getOrganizationId()) || t.getSlaDueAt() == null) {
				continue;
			}
			PmSlaPolicy policy = byId.get(t.getSlaPolicyId());
			PmProject pr = projectsById.get(t.getProjectId());
			if (policy == null || pr == null || pr.isArchived()) {
				continue;
			}
			n++;
			Instant warnAt = t.getSlaDueAt().minus(policy.getWarnHoursBefore(), ChronoUnit.HOURS);
			if (now.isAfter(warnAt) && now.isBefore(t.getSlaDueAt())) {
				alerts.notify(org, slaRecipients(org, t, pr), null, PmAlertService.safeAlert("SLA_WARN",
						"SLA warning: " + t.getTitle(), "This task is approaching its SLA in " + pr.getName() + ".",
						TaskService.link(t), "sla-warn:" + t.getId() + ":" + t.getSlaDueAt(), t));
			}
			if (!now.isBefore(t.getSlaDueAt()) && t.getSlaBreachedAt() == null) {
				t.setSlaBreachedAt(now);
				tasks.save(t);
				alerts.notify(org, slaRecipients(org, t, pr), null, PmAlertService.safeAlert("SLA_BREACH",
						"SLA breached: " + t.getTitle(), "This task missed its SLA in " + pr.getName() + ".",
						TaskService.link(t), "sla-breach:" + t.getId() + ":" + t.getSlaDueAt(), t));
			}
			if (t.getSlaBreachedAt() != null && t.getEscalatedAt() == null
					&& (policy.getEscalateQueueId() != null || policy.getEscalateRoleKey() != null)) {
				escalate(org, t, pr, policy);
			}
		}
		return n;
	}

	private void escalate(UUID org, PmTask t, PmProject pr, PmSlaPolicy policy) {
		t.setEscalatedAt(Instant.now());
		if (policy.getEscalateQueueId() != null) {
			t.setQueueId(policy.getEscalateQueueId());
		}
		tasks.save(t);
		Set<UUID> to = new HashSet<>(slaRecipients(org, t, pr));
		if (policy.getEscalateRoleKey() != null) {
			to.addAll(queueService.usersWithRole(org, policy.getEscalateRoleKey()));
		}
		if (policy.getEscalateQueueId() != null) {
			queues.findByIdAndOrganizationId(policy.getEscalateQueueId(), org).ifPresent(q -> {
				if (q.getRoleKey() != null) {
					to.addAll(queueService.usersWithRole(org, q.getRoleKey()));
				}
			});
		}
		alerts.notify(org, to, null, PmAlertService.safeAlert("ESCALATED", "Escalated: " + t.getTitle(),
				"This task was escalated after an SLA breach in " + pr.getName() + ".", TaskService.link(t),
				"escalated:" + t.getId(), t));
	}

	private List<UUID> slaRecipients(UUID org, PmTask t, PmProject pr) {
		Set<UUID> to = new HashSet<>();
		people.findByTaskId(t.getId()).stream().filter(x -> PmTaskPerson.ASSIGNEE.equals(x.getKind()))
				.forEach(x -> to.add(x.getUserId()));
		to.add(pr.getOwnerUserId());
		to.remove(null);
		return new ArrayList<>(to);
	}

	/* ── Recurring tasks ────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<RecurrenceView> listRecurrences(UserPrincipal p, UUID projectId) {
		support.require(p);
		PmProject pr = access.project(p, projectId);
		return recurrences.findByProjectIdOrderByNextRunDateAsc(pr.getId()).stream().map(r -> viewRec(r, pr)).toList();
	}

	@Transactional
	public RecurrenceView createRecurrence(UserPrincipal p, UUID projectId, RecurrenceRequest r) {
		support.require(p);
		PmProject pr = access.project(p, projectId);
		access.require(p, pr, PmAccess.EDITOR, "Only editors and leads can set up recurring tasks.");
		PmRecurrence row = new PmRecurrence();
		row.setOrganizationId(p.organizationId());
		row.setProjectId(pr.getId());
		applyRec(p.organizationId(), pr, row, r, true);
		recurrences.save(row);
		audit.record(p, "RECURRENCE_CREATED", pr, null, row.getTitle());
		return viewRec(row, pr);
	}

	@Transactional
	public RecurrenceView updateRecurrence(UserPrincipal p, UUID id, RecurrenceRequest r) {
		support.require(p);
		PmRecurrence row = recurrences.findByIdAndOrganizationId(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Recurring schedule not found."));
		PmProject pr = access.project(p, row.getProjectId());
		access.require(p, pr, PmAccess.EDITOR, "Only editors and leads can change recurring tasks.");
		applyRec(p.organizationId(), pr, row, r, false);
		recurrences.save(row);
		return viewRec(row, pr);
	}

	@Transactional
	public void deleteRecurrence(UserPrincipal p, UUID id) {
		support.require(p);
		PmRecurrence row = recurrences.findByIdAndOrganizationId(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Recurring schedule not found."));
		PmProject pr = access.project(p, row.getProjectId());
		access.require(p, pr, PmAccess.EDITOR, "Only editors and leads can remove recurring tasks.");
		row.setActive(false);
		recurrences.save(row);
	}

	@Transactional
	public int spawnRecurrences(LocalDate until) {
		int n = 0;
		for (PmRecurrence r : recurrences.findDue(until)) {
			if (!support.moduleOn(r.getOrganizationId(), BillingModule.PROJECTS)) {
				continue;
			}
			PmProject pr = projects.findById(r.getProjectId()).orElse(null);
			if (pr == null || pr.isArchived() || pr.getDeletedAt() != null) {
				continue;
			}
			while (r.isActive() && !r.getNextRunDate().isAfter(until)
					&& (r.getUntilDate() == null || !r.getNextRunDate().isAfter(r.getUntilDate()))) {
				if (tasks.findOpenByRecurrence(r.getId()).isEmpty()) {
					spawnOne(r, pr);
					n++;
				}
				r.setNextRunDate(nextDate(r.getNextRunDate(), r.getFrequency(), r.getIntervalN(), r.getByWeekday()));
				if (r.getUntilDate() != null && r.getNextRunDate().isAfter(r.getUntilDate())) {
					r.setActive(false);
				}
				recurrences.save(r);
			}
		}
		return n;
	}

	private void spawnOne(PmRecurrence r, PmProject pr) {
		UUID org = r.getOrganizationId();
		PmStatus status = r.getStatusId() == null ? support.firstOpen(org, pr.getId())
				: support.statusForProject(org, pr.getId(), r.getStatusId());
		PmTask t = new PmTask();
		t.setOrganizationId(org);
		t.setProjectId(pr.getId());
		t.setTitle(r.getTitle());
		t.setNotes(r.getNotes());
		t.setPriority(r.getPriority());
		t.setClinical(r.isClinical());
		t.setQueueId(r.getQueueId());
		t.setStatusId(status.getId());
		t.setMilestoneId(r.getMilestoneId());
		t.setCategoryId(r.getCategoryId());
		t.setDepartmentId(r.getDepartmentId());
		t.setLocationId(r.getLocationId());
		t.setDueDate(r.getNextRunDate());
		t.setRecurrenceId(r.getId());
		t.setPosition(tasks.maxPosition(pr.getId(), status.getId()) + 1);
		sla.apply(t);
		tasks.save(t);
		if (r.getAssigneeUserId() != null) {
			PmTaskPerson a = new PmTaskPerson();
			a.setOrganizationId(org);
			a.setTaskId(t.getId());
			a.setUserId(r.getAssigneeUserId());
			a.setKind(PmTaskPerson.ASSIGNEE);
			people.save(a);
			access.ensureMember(pr, r.getAssigneeUserId());
		}
		r.setLastTaskId(t.getId());
		Set<UUID> to = new HashSet<>();
		if (r.getAssigneeUserId() != null) {
			to.add(r.getAssigneeUserId());
		}
		to.add(pr.getOwnerUserId());
		alerts.notify(org, to, null, PmAlertService.safeAlert("RECURRING", "Recurring task: " + t.getTitle(),
				"A scheduled task was created in " + pr.getName() + ".", TaskService.link(t),
				"recurring:" + r.getId() + ":" + r.getNextRunDate(), t));
	}

	private void applyRec(UUID org, PmProject pr, PmRecurrence row, RecurrenceRequest r, boolean creating) {
		row.setTitle(PmSupport.required(r.title(), 300, "A title"));
		row.setNotes(PmSupport.clean(r.notes(), 10000));
		row.setPriority(TaskService.priority(r.priority()));
		row.setClinical(Boolean.TRUE.equals(r.clinical()));
		row.setQueueId(r.queueId() == null ? null : queueService.require(org, r.queueId()).getId());
		if (r.statusId() != null) {
			support.status(org, r.statusId());
		}
		row.setStatusId(r.statusId());
		row.setMilestoneId(r.milestoneId());
		row.setCategoryId(options.check(org, OptionService.CATEGORY, r.categoryId()));
		row.setDepartmentId(options.check(org, OptionService.DEPARTMENT, r.departmentId()));
		row.setLocationId(options.check(org, OptionService.LOCATION, r.locationId()));
		if (r.assigneeUserId() != null) {
			support.requireAssignable(org, r.assigneeUserId());
		}
		row.setAssigneeUserId(r.assigneeUserId());
		String freq = r.frequency() == null ? null : r.frequency().trim().toUpperCase(Locale.ROOT);
		if (creating || freq != null) {
			if (freq == null || !FREQS.contains(freq)) {
				throw ApiException.badRequest("Frequency must be daily, weekly or monthly.");
			}
			row.setFrequency(freq);
		}
		int interval = r.intervalN() == null ? (creating ? 1 : row.getIntervalN()) : r.intervalN();
		if (interval < 1 || interval > 90) {
			throw ApiException.badRequest("Interval must be between 1 and 90.");
		}
		row.setIntervalN(interval);
		row.setByWeekday(PmSupport.clean(r.byWeekday(), 40));
		LocalDate next = r.nextRunDate() == null ? (creating ? support.today(org) : row.getNextRunDate()) : r.nextRunDate();
		row.setNextRunDate(next);
		row.setUntilDate(r.untilDate());
		if (r.active() != null) {
			row.setActive(r.active());
		} else if (creating) {
			row.setActive(true);
		}
	}

	private RecurrenceView viewRec(PmRecurrence r, PmProject pr) {
		String qName = r.getQueueId() == null ? null : queues.findById(r.getQueueId()).map(PmQueue::getName).orElse(null);
		return new RecurrenceView(r.getId(), r.getProjectId(), pr.getName(), r.getTitle(), r.getNotes(), r.getPriority(),
				r.isClinical(), r.getQueueId(), qName, r.getStatusId(), r.getMilestoneId(), r.getCategoryId(), r.getDepartmentId(),
				r.getLocationId(), r.getAssigneeUserId(),
				r.getAssigneeUserId() == null ? null : support.name(r.getAssigneeUserId()), r.getFrequency(), r.getIntervalN(),
				r.getByWeekday(), r.getNextRunDate(), r.getUntilDate(), r.isActive(), r.getLastTaskId());
	}

	static LocalDate nextDate(LocalDate from, String frequency, int interval, String byWeekday) {
		return switch (frequency) {
			case "DAILY" -> from.plusDays(interval);
			case "WEEKLY" -> from.plusWeeks(interval);
			case "MONTHLY" -> from.plusMonths(interval);
			default -> from.plusDays(interval);
		};
	}

	/* ── Daily checklists ───────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<ChecklistTemplateView> listTemplates(UserPrincipal p) {
		support.require(p);
		return templates.findByOrganizationIdOrderByPositionAsc(p.organizationId()).stream().map(this::viewTemplate).toList();
	}

	@Transactional
	public ChecklistTemplateView saveTemplate(UserPrincipal p, UUID id, ChecklistTemplateRequest r) {
		support.requireAdmin(p);
		UUID org = p.organizationId();
		PmChecklistTemplate tpl = id == null ? new PmChecklistTemplate()
				: templates.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Checklist not found."));
		if (id == null) {
			tpl.setOrganizationId(org);
			tpl.setPosition(templates.findByOrganizationIdOrderByPositionAsc(org).size());
		}
		tpl.setName(PmSupport.required(r.name(), 120, "A checklist name"));
		tpl.setLocationId(options.check(org, OptionService.LOCATION, r.locationId()));
		tpl.setActive(r.active() == null || r.active());
		templates.save(tpl);
		templateItems.deleteByTemplateId(tpl.getId());
		List<ChecklistTemplateItemRequest> items = r.items() == null ? List.of() : r.items();
		if (items.size() > 50) {
			throw ApiException.badRequest("A checklist can have up to 50 items.");
		}
		int i = 0;
		for (ChecklistTemplateItemRequest item : items) {
			PmChecklistTemplateItem row = new PmChecklistTemplateItem();
			row.setOrganizationId(org);
			row.setTemplateId(tpl.getId());
			row.setText(PmSupport.required(item.text(), 300, "A checklist item"));
			row.setRequiresSignOff(Boolean.TRUE.equals(item.requiresSignOff()));
			row.setPosition(i++);
			templateItems.save(row);
		}
		return viewTemplate(tpl);
	}

	@Transactional
	public void deleteTemplate(UserPrincipal p, UUID id) {
		support.requireAdmin(p);
		PmChecklistTemplate tpl = templates.findByIdAndOrganizationId(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Checklist not found."));
		templateItems.deleteByTemplateId(tpl.getId());
		templates.delete(tpl);
	}

	@Transactional
	public List<ChecklistRunView> todaysRuns(UserPrincipal p) {
		support.require(p);
		UUID org = p.organizationId();
		LocalDate today = support.today(org);
		ensureRuns(org, today);
		return runs.findByOrganizationIdAndRunDateOrderByCreatedAtAsc(org, today).stream().map(this::viewRun).toList();
	}

	@Transactional
	public ChecklistRunView updateRunItem(UserPrincipal p, UUID itemId, ChecklistRunItemRequest r) {
		support.require(p);
		PmChecklistRunItem item = runItems.findByIdAndOrganizationId(itemId, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Checklist item not found."));
		PmChecklistRun run = runs.findByIdAndOrganizationId(item.getRunId(), p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Checklist not found."));
		if ("DONE".equals(run.getStatus())) {
			throw ApiException.badRequest("This checklist is already finished for the day.");
		}
		if (Boolean.TRUE.equals(r.done()) || Boolean.TRUE.equals(r.signOff())) {
			if (item.isRequiresSignOff() || Boolean.TRUE.equals(r.signOff())) {
				item.setDone(true);
				item.setSignedOffByUserId(p.userId());
				item.setSignedOffAt(Instant.now());
			} else {
				item.setDone(true);
			}
		} else if (Boolean.FALSE.equals(r.done())) {
			item.setDone(false);
			item.setSignedOffByUserId(null);
			item.setSignedOffAt(null);
		}
		runItems.save(item);
		List<PmChecklistRunItem> all = runItems.findByRunIdOrderByPositionAsc(run.getId());
		boolean complete = all.stream().allMatch(PmChecklistRunItem::isDone);
		if (complete) {
			run.setStatus("DONE");
			run.setCompletedAt(Instant.now());
			runs.save(run);
		}
		return viewRun(run);
	}

	@Transactional
	public int ensureRunsForOrg(UUID org, LocalDate day) {
		if (!support.moduleOn(org, BillingModule.PROJECTS)) {
			return 0;
		}
		return ensureRuns(org, day);
	}

	private int ensureRuns(UUID org, LocalDate day) {
		int n = 0;
		for (PmChecklistTemplate tpl : templates.findByOrganizationIdAndActiveTrueOrderByPositionAsc(org)) {
			if (runs.findByTemplateIdAndRunDate(tpl.getId(), day).isPresent()) {
				continue;
			}
			PmChecklistRun run = new PmChecklistRun();
			run.setOrganizationId(org);
			run.setTemplateId(tpl.getId());
			run.setRunDate(day);
			run.setStatus("OPEN");
			runs.save(run);
			for (PmChecklistTemplateItem item : templateItems.findByTemplateIdOrderByPositionAsc(tpl.getId())) {
				PmChecklistRunItem ri = new PmChecklistRunItem();
				ri.setOrganizationId(org);
				ri.setRunId(run.getId());
				ri.setText(item.getText());
				ri.setRequiresSignOff(item.isRequiresSignOff());
				ri.setPosition(item.getPosition());
				runItems.save(ri);
			}
			n++;
		}
		return n;
	}

	private ChecklistTemplateView viewTemplate(PmChecklistTemplate tpl) {
		List<ChecklistTemplateItemView> items = templateItems.findByTemplateIdOrderByPositionAsc(tpl.getId()).stream()
				.map(i -> new ChecklistTemplateItemView(i.getId(), i.getText(), i.isRequiresSignOff(), i.getPosition()))
				.toList();
		return new ChecklistTemplateView(tpl.getId(), tpl.getName(), tpl.getLocationId(), tpl.isActive(), tpl.getPosition(), items);
	}

	private ChecklistRunView viewRun(PmChecklistRun run) {
		String name = templates.findById(run.getTemplateId()).map(PmChecklistTemplate::getName).orElse("Checklist");
		List<PmChecklistRunItem> items = runItems.findByRunIdOrderByPositionAsc(run.getId());
		Map<UUID, String> names = support.names(items.stream().map(PmChecklistRunItem::getSignedOffByUserId).toList());
		List<ChecklistRunItemView> views = items.stream()
				.map(i -> new ChecklistRunItemView(i.getId(), i.getText(), i.isRequiresSignOff(), i.isDone(), i.getSignedOffByUserId(),
						i.getSignedOffByUserId() == null ? null : names.get(i.getSignedOffByUserId()), i.getSignedOffAt(),
						i.getPosition()))
				.toList();
		int done = (int) items.stream().filter(PmChecklistRunItem::isDone).count();
		return new ChecklistRunView(run.getId(), run.getTemplateId(), name, run.getRunDate(), run.getStatus(), run.getCompletedAt(),
				views, done, items.size());
	}

	/* ── Shift handover ─────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<HandoverView> listHandovers(UserPrincipal p) {
		support.require(p);
		UUID org = p.organizationId();
		List<PmHandover> pending = handovers.findPendingForUser(org, p.userId());
		List<PmHandover> recent = handovers.findTop30ByOrganizationIdOrderByCreatedAtDesc(org);
		LinkedHandovers merged = mergeHandovers(pending, recent);
		return merged.rows().stream().map(h -> viewHandover(p, h)).toList();
	}

	private record LinkedHandovers(List<PmHandover> rows) {
	}

	private static LinkedHandovers mergeHandovers(List<PmHandover> pending, List<PmHandover> recent) {
		Map<UUID, PmHandover> map = new java.util.LinkedHashMap<>();
		pending.forEach(h -> map.put(h.getId(), h));
		recent.forEach(h -> map.putIfAbsent(h.getId(), h));
		return new LinkedHandovers(new ArrayList<>(map.values()));
	}

	@Transactional
	public HandoverView createHandover(UserPrincipal p, HandoverRequest r) {
		support.require(p);
		UUID org = p.organizationId();
		if (r.toUserId() == null && r.toQueueId() == null) {
			throw ApiException.badRequest("Pick a person or a queue for the handover.");
		}
		if (r.toUserId() != null) {
			support.requireAssignable(org, r.toUserId());
		}
		if (r.toQueueId() != null) {
			queueService.require(org, r.toQueueId());
		}
		List<PmTask> open = tasks.findAssigned(org, p.userId()).stream()
				.filter(t -> t.getCompletedAt() == null)
				.sorted(Comparator.comparing(PmTask::getDueDate, Comparator.nullsLast(Comparator.naturalOrder())))
				.toList();
		if (r.taskIds() != null && !r.taskIds().isEmpty()) {
			Set<UUID> want = new HashSet<>(r.taskIds());
			open = open.stream().filter(t -> want.contains(t.getId())).toList();
		}
		StringBuilder summary = new StringBuilder();
		summary.append(open.size()).append(" open task(s) handed over. Titles only — no patient details.\n");
		for (PmTask t : open) {
			summary.append("- ").append(PmSupport.clean(t.getTitle(), 200)).append('\n');
		}
		PmHandover h = new PmHandover();
		h.setOrganizationId(org);
		h.setFromUserId(p.userId());
		h.setToUserId(r.toUserId());
		h.setToQueueId(r.toQueueId());
		h.setShiftDate(r.shiftDate() == null ? support.today(org) : r.shiftDate());
		h.setSummary(PmSupport.clean(summary.toString(), 8000));
		h.setOpenTaskCount(open.size());
		h.setNotes(PmSupport.clean(r.notes(), 4000));
		handovers.save(h);
		for (PmTask t : open) {
			PmHandoverTask ht = new PmHandoverTask();
			ht.setOrganizationId(org);
			ht.setHandoverId(h.getId());
			ht.setTaskId(t.getId());
			ht.setTaskTitle(PmSupport.clean(t.getTitle(), 300));
			handoverTasks.save(ht);
		}
		Set<UUID> to = new HashSet<>();
		if (r.toUserId() != null) {
			to.add(r.toUserId());
		}
		if (r.toQueueId() != null) {
			queues.findByIdAndOrganizationId(r.toQueueId(), org).ifPresent(q -> {
				if (q.getRoleKey() != null) {
					to.addAll(queueService.usersWithRole(org, q.getRoleKey()));
				}
			});
		}
		alerts.notify(org, to, p.userId(), PmAlertService.safeAlert("HANDOVER",
				"Shift handover from " + support.name(p.userId()),
				h.getOpenTaskCount() + " open task(s). Open Projects to acknowledge.",
				"/app/projects/handovers", "handover:" + h.getId(), null));
		audit.record(p, "HANDOVER_CREATED", null, null, h.getOpenTaskCount() + " tasks");
		return viewHandover(p, h);
	}

	@Transactional
	public HandoverView acknowledge(UserPrincipal p, UUID id) {
		support.require(p);
		PmHandover h = handovers.findByIdAndOrganizationId(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Handover not found."));
		if (h.getAcknowledgedAt() != null) {
			return viewHandover(p, h);
		}
		boolean forMe = p.userId().equals(h.getToUserId())
				|| (h.getToQueueId() != null && queueService.queuesICanClaim(p).contains(h.getToQueueId()))
				|| support.isAdmin(p);
		if (!forMe) {
			throw ApiException.forbidden("This handover isn't for you.");
		}
		h.setAcknowledgedAt(Instant.now());
		h.setAcknowledgedByUserId(p.userId());
		handovers.save(h);
		alerts.notify(p.organizationId(), List.of(h.getFromUserId()), p.userId(),
				PmAlertService.safeAlert("HANDOVER_ACK", "Handover acknowledged",
						support.name(p.userId()) + " acknowledged your shift handover.",
						"/app/projects/handovers", "handover-ack:" + h.getId(), null));
		return viewHandover(p, h);
	}

	private HandoverView viewHandover(UserPrincipal p, PmHandover h) {
		List<HandoverTaskView> taskViews = handoverTasks.findByHandoverId(h.getId()).stream()
				.map(t -> new HandoverTaskView(t.getTaskId(), t.getTaskTitle())).toList();
		String qName = h.getToQueueId() == null ? null : queues.findById(h.getToQueueId()).map(PmQueue::getName).orElse(null);
		boolean canAck = h.getAcknowledgedAt() == null && (p.userId().equals(h.getToUserId())
				|| (h.getToQueueId() != null && queueService.queuesICanClaim(p).contains(h.getToQueueId()))
				|| support.isAdmin(p));
		return new HandoverView(h.getId(), h.getFromUserId(), support.name(h.getFromUserId()), h.getToUserId(),
				h.getToUserId() == null ? null : support.name(h.getToUserId()), h.getToQueueId(), qName, h.getShiftDate(),
				h.getSummary(), h.getOpenTaskCount(), h.getNotes(), h.getAcknowledgedAt(),
				h.getAcknowledgedByUserId() == null ? null : support.name(h.getAcknowledgedByUserId()), h.getCreatedAt(), taskViews,
				canAck);
	}

	/* ── Compliance calendar ────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<ComplianceItemView> listCompliance(UserPrincipal p, LocalDate from, LocalDate to) {
		support.require(p);
		UUID org = p.organizationId();
		List<PmComplianceItem> rows;
		if (from != null && to != null) {
			rows = compliance.findBetween(org, from, to);
		} else {
			rows = compliance.findByOrganizationIdOrderByNextDueAsc(org);
		}
		return rows.stream().map(this::viewCompliance).toList();
	}

	@Transactional
	public ComplianceItemView saveCompliance(UserPrincipal p, UUID id, ComplianceItemRequest r) {
		support.requireAdmin(p);
		UUID org = p.organizationId();
		PmComplianceItem row = id == null ? new PmComplianceItem()
				: compliance.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Compliance item not found."));
		if (id == null) {
			row.setOrganizationId(org);
		}
		row.setTitle(PmSupport.required(r.title(), 200, "A title"));
		row.setDescription(PmSupport.clean(r.description(), 4000));
		String cadence = r.cadence() == null ? null : r.cadence().trim().toUpperCase(Locale.ROOT);
		if (cadence == null || !CADENCES.contains(cadence)) {
			throw ApiException.badRequest("Cadence must be once, monthly, quarterly or yearly.");
		}
		row.setCadence(cadence);
		row.setNextDue(r.nextDue() == null ? support.today(org) : r.nextDue());
		if (r.ownerUserId() != null) {
			support.requireAssignable(org, r.ownerUserId());
		}
		row.setOwnerUserId(r.ownerUserId());
		row.setQueueId(r.queueId() == null ? null : queueService.require(org, r.queueId()).getId());
		if (r.projectId() != null) {
			access.project(p, r.projectId());
		}
		row.setProjectId(r.projectId());
		row.setClinical(Boolean.TRUE.equals(r.clinical()));
		row.setActive(r.active() == null || r.active());
		compliance.save(row);
		return viewCompliance(row);
	}

	@Transactional
	public void deleteCompliance(UserPrincipal p, UUID id) {
		support.requireAdmin(p);
		PmComplianceItem row = compliance.findByIdAndOrganizationId(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Compliance item not found."));
		compliance.delete(row);
	}

	@Transactional
	public int generateCompliance(LocalDate until) {
		int n = 0;
		for (PmComplianceItem item : compliance.findDue(until)) {
			if (!support.moduleOn(item.getOrganizationId(), BillingModule.PROJECTS)) {
				continue;
			}
			UUID org = item.getOrganizationId();
			PmSettings settings = support.settings(org);
			UUID projectId = item.getProjectId() != null ? item.getProjectId() : settings.getAutoProjectId();
			if (projectId == null) {
				continue;
			}
			PmProject pr = projects.findById(projectId).orElse(null);
			if (pr == null || pr.isArchived() || !org.equals(pr.getOrganizationId())) {
				continue;
			}
			String source = "compliance:" + item.getId() + ":" + item.getNextDue();
			if (tasks.findByOrganizationIdAndSourceKey(org, source).isPresent()) {
				advanceCompliance(item);
				continue;
			}
			PmStatus status = support.firstOpen(org);
			PmTask t = new PmTask();
			t.setOrganizationId(org);
			t.setProjectId(pr.getId());
			t.setTitle(item.getTitle());
			t.setNotes(item.getDescription());
			t.setClinical(item.isClinical());
			t.setQueueId(item.getQueueId());
			t.setStatusId(status.getId());
			t.setDueDate(item.getNextDue());
			t.setPriority("HIGH");
			t.setSourceKey(source);
			t.setPosition(tasks.maxPosition(pr.getId(), status.getId()) + 1);
			sla.apply(t);
			tasks.save(t);
			if (item.getOwnerUserId() != null) {
				PmTaskPerson a = new PmTaskPerson();
				a.setOrganizationId(org);
				a.setTaskId(t.getId());
				a.setUserId(item.getOwnerUserId());
				a.setKind(PmTaskPerson.ASSIGNEE);
				people.save(a);
				access.ensureMember(pr, item.getOwnerUserId());
			}
			item.setLastGeneratedTaskId(t.getId());
			advanceCompliance(item);
			n++;
			Set<UUID> to = new HashSet<>();
			if (item.getOwnerUserId() != null) {
				to.add(item.getOwnerUserId());
			}
			to.add(pr.getOwnerUserId());
			alerts.notify(org, to, null, PmAlertService.safeAlert("COMPLIANCE", "Compliance due: " + item.getTitle(),
					"A compliance task is due in " + pr.getName() + ".", TaskService.link(t), source, t));
		}
		return n;
	}

	private void advanceCompliance(PmComplianceItem item) {
		LocalDate next = switch (item.getCadence()) {
			case "MONTHLY" -> item.getNextDue().plusMonths(1);
			case "QUARTERLY" -> item.getNextDue().plusMonths(3);
			case "YEARLY" -> item.getNextDue().plusYears(1);
			default -> {
				item.setActive(false);
				yield item.getNextDue();
			}
		};
		if (!"ONCE".equals(item.getCadence())) {
			item.setNextDue(next);
		} else {
			item.setActive(false);
		}
		compliance.save(item);
	}

	private ComplianceItemView viewCompliance(PmComplianceItem c) {
		String qName = c.getQueueId() == null ? null : queues.findById(c.getQueueId()).map(PmQueue::getName).orElse(null);
		String pName = c.getProjectId() == null ? null : projects.findById(c.getProjectId()).map(PmProject::getName).orElse(null);
		return new ComplianceItemView(c.getId(), c.getTitle(), c.getDescription(), c.getCadence(), c.getNextDue(),
				c.getOwnerUserId(), c.getOwnerUserId() == null ? null : support.name(c.getOwnerUserId()), c.getQueueId(), qName,
				c.getProjectId(), pName, c.isClinical(), c.isActive(), c.getLastGeneratedTaskId());
	}
}
