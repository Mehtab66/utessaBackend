package com.crm.crm_backend.projects.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.projects.api.PmDtos.ApprovalDecisionRequest;
import com.crm.crm_backend.projects.api.PmDtos.ApprovalView;
import com.crm.crm_backend.projects.api.PmDtos.AutomationRuleRequest;
import com.crm.crm_backend.projects.api.PmDtos.AutomationRuleView;
import com.crm.crm_backend.projects.domain.PmApprovalRequest;
import com.crm.crm_backend.projects.domain.PmAutomationRule;
import com.crm.crm_backend.projects.domain.PmProject;
import com.crm.crm_backend.projects.domain.PmSettings;
import com.crm.crm_backend.projects.domain.PmStatus;
import com.crm.crm_backend.projects.domain.PmTask;
import com.crm.crm_backend.projects.infrastructure.PmApprovalRequestRepository;
import com.crm.crm_backend.projects.infrastructure.PmAutomationRuleRepository;
import com.crm.crm_backend.projects.infrastructure.PmProjectRepository;
import com.crm.crm_backend.projects.infrastructure.PmSettingsRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Phase 4: "when this, do that" rules plus approval steps. */
@Service("pmAutomationService")
public class AutomationService {

	private static final Logger log = LoggerFactory.getLogger(AutomationService.class);
	private static final Set<String> TRIGGERS = Set.of("TASK_CREATED", "TASK_DONE", "TASK_STAT", "TASK_OVERDUE", "PRIORITY_IS");
	private static final Set<String> ACTIONS = Set.of("NOTIFY_LEADS", "SET_PRIORITY", "ASSIGN_QUEUE", "CREATE_FOLLOWUP", "MARK_CLINICAL");
	private static final int MAX_RULES = 40;

	private final PmAutomationRuleRepository rules;
	private final PmApprovalRequestRepository approvals;
	private final PmTaskRepository tasks;
	private final PmProjectRepository projects;
	private final PmSupport support;
	private final PmAccess access;
	private final PmSla sla;
	private final PmAlertService alerts;
	private final QueueService queues;
	private final PmSettingsRepository settingsRepo;
	private final ObjectMapper json;

	public AutomationService(PmAutomationRuleRepository rules, PmApprovalRequestRepository approvals, PmTaskRepository tasks,
			PmProjectRepository projects, PmSupport support, PmAccess access, PmSla sla, PmAlertService alerts,
			QueueService queues, PmSettingsRepository settingsRepo, ObjectMapper json) {
		this.rules = rules;
		this.approvals = approvals;
		this.tasks = tasks;
		this.projects = projects;
		this.support = support;
		this.access = access;
		this.sla = sla;
		this.alerts = alerts;
		this.queues = queues;
		this.settingsRepo = settingsRepo;
		this.json = json;
	}

	@Transactional(readOnly = true)
	public List<AutomationRuleView> listRules(UserPrincipal p) {
		support.requireAdmin(p);
		return rules.findByOrganizationIdOrderByPositionAsc(p.organizationId()).stream().map(this::viewRule).toList();
	}

	@Transactional
	public AutomationRuleView saveRule(UserPrincipal p, UUID id, AutomationRuleRequest r) {
		support.requireAdmin(p);
		UUID org = p.organizationId();
		PmAutomationRule rule = id == null ? new PmAutomationRule()
				: rules.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Rule not found."));
		if (id == null && rules.countByOrganizationId(org) >= MAX_RULES) {
			throw ApiException.badRequest("You can have up to " + MAX_RULES + " automation rules.");
		}
		rule.setName(PmSupport.required(r.name(), 120, "A rule name"));
		String trigger = r.triggerType() == null ? null : r.triggerType().trim().toUpperCase(Locale.ROOT);
		if (trigger == null || !TRIGGERS.contains(trigger)) {
			throw ApiException.badRequest("Pick a valid trigger.");
		}
		String action = r.actionType() == null ? null : r.actionType().trim().toUpperCase(Locale.ROOT);
		if (action == null || !ACTIONS.contains(action)) {
			throw ApiException.badRequest("Pick a valid action.");
		}
		rule.setTriggerType(trigger);
		rule.setActionType(action);
		rule.setTriggerJson(cleanJson(r.triggerJson()));
		rule.setActionJson(cleanJson(r.actionJson()));
		rule.setActive(r.active() == null || r.active());
		rule.setRequireApproval(Boolean.TRUE.equals(r.requireApproval()));
		if (id == null) {
			rule.setOrganizationId(org);
			rule.setCreatedByUserId(p.userId());
			rule.setPosition(rules.countByOrganizationId(org));
		}
		rules.save(rule);
		return viewRule(rule);
	}

	@Transactional
	public void deleteRule(UserPrincipal p, UUID id) {
		support.requireAdmin(p);
		PmAutomationRule rule = rules.findByIdAndOrganizationId(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Rule not found."));
		rules.delete(rule);
	}

	@Transactional(readOnly = true)
	public List<ApprovalView> listApprovals(UserPrincipal p, String status) {
		support.require(p);
		UUID org = p.organizationId();
		List<PmApprovalRequest> rows = status == null || status.isBlank()
				? approvals.findByOrganizationIdOrderByCreatedAtDesc(org)
				: approvals.findByOrganizationIdAndStatusOrderByCreatedAtDesc(org, status.trim().toUpperCase(Locale.ROOT));
		return rows.stream().limit(100).map(a -> viewApproval(org, a)).toList();
	}

	@Transactional
	public ApprovalView decide(UserPrincipal p, UUID id, boolean approve, ApprovalDecisionRequest body) {
		support.requireAdmin(p);
		UUID org = p.organizationId();
		PmApprovalRequest a = approvals.findByIdAndOrganizationId(id, org)
				.orElseThrow(() -> ApiException.notFound("Approval not found."));
		if (!"PENDING".equals(a.getStatus())) {
			throw ApiException.badRequest("This approval was already decided.");
		}
		a.setStatus(approve ? "APPROVED" : "REJECTED");
		a.setDecidedByUserId(p.userId());
		a.setDecidedAt(Instant.now());
		a.setNote(PmSupport.clean(body == null ? null : body.note(), 500));
		approvals.save(a);
		if (approve) {
			JsonNode payload = readJson(a.getPayloadJson());
			PmAutomationRule rule = a.getRuleId() == null ? null
					: rules.findByIdAndOrganizationId(a.getRuleId(), org).orElse(null);
			PmTask task = a.getTaskId() == null ? null : tasks.findByIdAndOrganizationId(a.getTaskId(), org).orElse(null);
			PmProject project = a.getProjectId() == null ? null
					: projects.findByIdAndOrganizationId(a.getProjectId(), org).orElse(null);
			if (rule != null && task != null && project != null) {
				runAction(org, rule, task, project, p.userId(), payload.path("actionJson").asText(rule.getActionJson()));
			}
		}
		return viewApproval(org, a);
	}

	/** Called from TaskService after create / status / priority changes. */
	@Transactional
	public void onTaskEvent(UUID org, String trigger, PmTask task, PmProject project, UUID actorUserId) {
		if (org == null || task == null || project == null || !support.moduleOn(org, BillingModule.PROJECTS)) {
			return;
		}
		List<PmAutomationRule> matches = rules.findByOrganizationIdAndActiveTrueAndTriggerTypeOrderByPositionAsc(org, trigger);
		for (PmAutomationRule rule : matches) {
			if (!matchesFilters(rule, task, project)) {
				continue;
			}
			try {
				if (rule.isRequireApproval()) {
					queueApproval(org, rule, task, project, actorUserId);
				} else {
					runAction(org, rule, task, project, actorUserId, rule.getActionJson());
				}
			} catch (RuntimeException ex) {
				log.warn("Projects automation rule {} failed: {}", rule.getId(), ex.getMessage());
			}
		}
	}

	/** Nightly/periodic: fire TASK_OVERDUE rules for newly overdue open tasks. */
	@Transactional
	public int runOverdueRules() {
		int n = 0;
		for (UUID org : tasks.organizationsWithOpenDueTasks()) {
			if (!support.moduleOn(org, BillingModule.PROJECTS)) {
				continue;
			}
			LocalDate today = support.today(org);
			List<PmTask> due = tasks.findOpenDueBy(org, today.minusDays(1));
			Map<UUID, PmProject> byId = projects.findAllById(due.stream().map(PmTask::getProjectId).distinct().toList()).stream()
					.collect(java.util.stream.Collectors.toMap(PmProject::getId, java.util.function.Function.identity()));
			for (PmTask t : due) {
				if (t.getDueDate() == null || !t.getDueDate().isBefore(today)) {
					continue;
				}
				PmProject pr = byId.get(t.getProjectId());
				if (pr == null || pr.isArchived()) {
					continue;
				}
				onTaskEvent(org, "TASK_OVERDUE", t, pr, null);
				n++;
			}
		}
		return n;
	}

	/** Daily summary email for each practice that opted in. */
	@Transactional
	public int sendDailySummaries() {
		int sent = 0;
		for (UUID org : projects.findDistinctOrganizationIds()) {
			if (!support.moduleOn(org, BillingModule.PROJECTS)) {
				continue;
			}
			PmSettings s = support.settings(org);
			if (!s.isDailySummaryEmail() || !s.isEmailAlerts()) {
				continue;
			}
			LocalDate today = support.today(org);
			if (today.equals(s.getLastDailySummaryOn())) {
				continue;
			}
			int hour = s.getDailySummaryHour() == null ? 7 : s.getDailySummaryHour();
			int nowHour = java.time.ZonedDateTime.now(java.time.ZoneId.of(s.getTimezone())).getHour();
			if (nowHour < hour) {
				continue;
			}
			List<PmTask> open = tasks.findOpenDueBy(org, today.plusDays(7));
			long overdue = open.stream().filter(t -> t.getDueDate() != null && t.getDueDate().isBefore(today)).count();
			long dueToday = open.stream().filter(t -> today.equals(t.getDueDate())).count();
			long stat = open.stream().filter(t -> "STAT".equals(t.getPriority())).count();
			String body = "Open tasks due in the next week: " + open.size()
					+ ". Overdue: " + overdue + ". Due today: " + dueToday + ". STAT: " + stat + ".";
			Set<UUID> leads = new HashSet<>();
			projects.findByOrganizationIdOrderByCreatedAtDesc(org).stream().filter(pr -> !pr.isArchived())
					.forEach(pr -> leads.addAll(access.leads(pr)));
			if (leads.isEmpty()) {
				continue;
			}
			alerts.notify(org, leads, null, new PmAlertService.Alert("DAILY_SUMMARY", "Projects daily summary", body,
					"/app/projects/reports", "daily:" + org + ":" + today));
			s.setLastDailySummaryOn(today);
			settingsRepo.save(s);
			sent++;
		}
		return sent;
	}

	private void queueApproval(UUID org, PmAutomationRule rule, PmTask task, PmProject project, UUID actor) {
		if (approvals.existsByOrganizationIdAndRuleIdAndTaskIdAndStatus(org, rule.getId(), task.getId(), "PENDING")) {
			return;
		}
		ObjectNode payload = json.createObjectNode();
		payload.put("triggerType", rule.getTriggerType());
		payload.put("actionType", rule.getActionType());
		payload.put("actionJson", rule.getActionJson());
		payload.put("taskTitle", task.getTitle());
		PmApprovalRequest a = new PmApprovalRequest();
		a.setOrganizationId(org);
		a.setRuleId(rule.getId());
		a.setTaskId(task.getId());
		a.setProjectId(project.getId());
		a.setStatus("PENDING");
		a.setPayloadJson(payload.toString());
		a.setRequestedByUserId(actor);
		approvals.save(a);
		alerts.notify(org, access.leads(project), actor, PmAlertService.safeAlert("APPROVAL",
				"Approval needed: " + rule.getName(),
				"Rule \"" + rule.getName() + "\" wants to run on \"" + task.getTitle() + "\" in " + project.getName() + ".",
				"/app/projects/approvals", "approval:" + a.getId(), task));
	}

	private void runAction(UUID org, PmAutomationRule rule, PmTask task, PmProject project, UUID actor, String actionJsonRaw) {
		JsonNode action = readJson(actionJsonRaw == null ? rule.getActionJson() : actionJsonRaw);
		switch (rule.getActionType()) {
			case "NOTIFY_LEADS" -> alerts.notify(org, access.leads(project), actor, PmAlertService.safeAlert("AUTOMATION",
					"Automation: " + rule.getName(),
					"Triggered on \"" + task.getTitle() + "\" in " + project.getName() + ".",
					TaskService.link(task), "auto-notify:" + rule.getId() + ":" + task.getId(), task));
			case "SET_PRIORITY" -> {
				String pri = action.path("priority").asText("HIGH").toUpperCase(Locale.ROOT);
				if (!List.of("LOW", "NORMAL", "HIGH", "URGENT", "STAT").contains(pri)) {
					pri = "HIGH";
				}
				if (!pri.equals(task.getPriority())) {
					task.setPriority(pri);
					tasks.save(task);
				}
			}
			case "ASSIGN_QUEUE" -> {
				String qid = action.path("queueId").asText(null);
				if (qid != null && !qid.isBlank()) {
					UUID queueId = UUID.fromString(qid);
					task.setQueueId(queues.require(org, queueId).getId());
					tasks.save(task);
				}
			}
			case "MARK_CLINICAL" -> {
				if (!task.isClinical()) {
					task.setClinical(true);
					tasks.save(task);
				}
			}
			case "CREATE_FOLLOWUP" -> {
				String title = action.path("title").asText("Follow-up: " + task.getTitle());
				title = PmSupport.clean(title, 300);
				String source = "auto-follow:" + rule.getId() + ":" + task.getId();
				if (tasks.findByOrganizationIdAndSourceKey(org, source).isPresent()) {
					return;
				}
				PmStatus open = support.firstOpen(org, project.getId());
				PmTask follow = new PmTask();
				follow.setOrganizationId(org);
				follow.setProjectId(project.getId());
				follow.setTitle(title);
				follow.setStatusId(open.getId());
				follow.setPriority(action.path("priority").asText("NORMAL"));
				follow.setClinical(task.isClinical());
				follow.setSourceKey(source);
				follow.setCreatedByUserId(actor);
				follow.setPosition(tasks.maxPosition(project.getId(), open.getId()) + 1);
				int days = action.path("dueInDays").asInt(3);
				follow.setDueDate(support.today(org).plusDays(Math.max(0, Math.min(days, 90))));
				sla.apply(follow);
				tasks.save(follow);
				alerts.notify(org, access.leads(project), actor, PmAlertService.safeAlert("AUTOMATION",
						"Follow-up created: " + follow.getTitle(),
						"Automation \"" + rule.getName() + "\" created a follow-up in " + project.getName() + ".",
						TaskService.link(follow), "auto-follow:" + follow.getId(), follow));
			}
			default -> {
			}
		}
	}

	private boolean matchesFilters(PmAutomationRule rule, PmTask task, PmProject project) {
		JsonNode f = readJson(rule.getTriggerJson());
		if (f.hasNonNull("projectId") && !f.get("projectId").asText().equals(project.getId().toString())) {
			return false;
		}
		if (f.hasNonNull("priority") && !f.get("priority").asText().equalsIgnoreCase(task.getPriority())) {
			return false;
		}
		if (f.path("clinicalOnly").asBoolean(false) && !task.isClinical()) {
			return false;
		}
		if ("PRIORITY_IS".equals(rule.getTriggerType())) {
			String want = f.path("priority").asText("STAT");
			return want.equalsIgnoreCase(task.getPriority());
		}
		return true;
	}

	private String cleanJson(String raw) {
		if (raw == null || raw.isBlank()) {
			return "{}";
		}
		try {
			return json.readTree(raw).toString();
		} catch (Exception e) {
			throw ApiException.badRequest("Trigger or action JSON is not valid.");
		}
	}

	private JsonNode readJson(String raw) {
		try {
			return json.readTree(raw == null || raw.isBlank() ? "{}" : raw);
		} catch (Exception e) {
			return json.createObjectNode();
		}
	}

	private AutomationRuleView viewRule(PmAutomationRule r) {
		return new AutomationRuleView(r.getId(), r.getName(), r.isActive(), r.getTriggerType(), r.getTriggerJson(),
				r.getActionType(), r.getActionJson(), r.isRequireApproval(), r.getPosition());
	}

	private ApprovalView viewApproval(UUID org, PmApprovalRequest a) {
		String ruleName = a.getRuleId() == null ? null
				: rules.findById(a.getRuleId()).map(PmAutomationRule::getName).orElse("Rule");
		String taskTitle = a.getTaskId() == null ? null
				: tasks.findById(a.getTaskId()).map(PmTask::getTitle).orElse("Task");
		String projectName = a.getProjectId() == null ? null
				: projects.findById(a.getProjectId()).map(PmProject::getName).orElse("Project");
		return new ApprovalView(a.getId(), a.getRuleId(), ruleName, a.getTaskId(), taskTitle, a.getProjectId(), projectName,
				a.getStatus(), a.getPayloadJson(), a.getNote(), a.getCreatedAt(), a.getDecidedAt(),
				support.name(a.getRequestedByUserId()), support.name(a.getDecidedByUserId()));
	}
}
