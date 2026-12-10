package com.crm.crm_backend.projects.api;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.crm.crm_backend.projects.domain.PmTemplate.TemplateTask;

/** Request and response bodies for the Projects API. */
public final class PmDtos {

	private PmDtos() {
	}

	/* ── Responses ──────────────────────────────────────────────────── */

	public record StatusView(UUID id, String name, String tone, int position, boolean done, long taskCount) {
	}

	public record Person(UUID userId, String name, String role, String roleName) {
	}

	public record Ref(UUID id, String name) {
	}

	/** A category, department, location or label. */
	public record OptionView(UUID id, String kind, String name, String tone, int position) {
	}

	/**
	 * What the signed-in person may do, which other modules can be linked from a task, and the practice's
	 * statuses, people and lists. canPurge = may empty the trash for good (practice owner only).
	 */
	public record Meta(boolean canManage, boolean linkPatients, boolean linkProviders, boolean linkVault, boolean canPurge,
			List<StatusView> statuses, List<Person> people, List<OptionView> options) {
	}

	public record MilestoneView(UUID id, String name, String description, LocalDate dueDate, boolean done, Instant doneAt, int position,
			long totalTasks, long doneTasks, boolean missed) {
	}

	public record MemberView(UUID userId, String name, String roleName, String role, boolean owner) {
	}

	/** myRole: LEAD, EDITOR, MEMBER or VIEWER, the signed-in person's role in this project. */
	public record ProjectRow(UUID id, String name, String description, UUID ownerUserId, String ownerName, String status,
			String priority, String color, UUID categoryId, UUID departmentId, UUID locationId, Long budgetCents, String visibility,
			LocalDate startDate, LocalDate endDate, long totalTasks, long doneTasks, long overdueTasks, long statTasks,
			long milestonesTotal, long milestonesDone, String myRole, boolean canEdit, boolean canDelete, Instant archivedAt,
			Instant createdAt) {
	}

	public record LinkView(String type, UUID id, String label) {
	}

	public record TaskView(UUID id, UUID projectId, String projectName, UUID parentId, String parentTitle, UUID milestoneId,
			String milestoneName, String title, String notes, UUID statusId, String statusName, String statusTone, boolean done,
			List<Ref> assignees, List<UUID> watcherIds, UUID reporterUserId, String reporterName, LocalDate startDate,
			LocalDate dueDate, String priority, UUID categoryId, UUID departmentId, UUID locationId, List<UUID> labelIds, int position,
			boolean overdue, int checksDone, int checksTotal, int subtasksDone, int subtasksTotal, int comments, int attachments,
			LinkView link, UUID createdByUserId, String createdByName, Instant completedAt, Instant createdAt, Instant updatedAt,
			boolean canEdit, boolean clinical, UUID queueId, String queueName, UUID slaPolicyId, Instant slaDueAt, boolean slaBreached,
			boolean escalated, UUID recurrenceId) {
	}

	public record ActivityView(UUID id, UUID taskId, String userName, String text, Instant createdAt) {
	}

	public record ProjectDetail(ProjectRow project, List<StatusView> statuses, List<TaskView> tasks, List<MilestoneView> milestones,
			List<MemberView> members, List<ActivityView> activity) {
	}

	public record CheckView(UUID id, String text, boolean done, int position, boolean requiresSignOff, UUID signedOffByUserId,
			String signedOffByName, Instant signedOffAt) {
	}

	public record CommentView(UUID id, UUID authorUserId, String authorName, String body, Instant createdAt, boolean canDelete) {
	}

	/** kind: FILE (uploaded here), LINK (a web address) or VAULT (a file in the Operations document vault). */
	public record AttachmentView(UUID id, String kind, String name, String url, String contentType, Long sizeBytes, UUID vaultFileId,
			String uploadedByName, Instant createdAt, boolean canDelete) {
	}

	public record TaskDetail(TaskView task, List<TaskView> subtasks, List<CheckView> checks, List<CommentView> comments,
			List<AttachmentView> attachments, List<ActivityView> activity, boolean canDelete, boolean watching) {
	}

	public record AuditView(UUID id, String userName, String action, UUID projectId, String projectName, UUID taskId, String taskTitle,
			boolean patientLinked, String details, Instant createdAt) {
	}

	/** type: PROJECT or TASK. Items are removed for good on purgeOn. */
	public record TrashItem(String type, UUID id, String name, String projectName, String deletedByName, Instant deletedAt,
			LocalDate purgeOn, boolean canRestore) {
	}

	public record BulkResult(int changed, int skipped, List<String> problems) {
	}

	public record TemplateView(String id, String name, String description, boolean builtIn, List<TemplateTask> tasks) {
	}

	public record SettingsView(String timezone, boolean reminders, int dueSoonDays, boolean emailAlerts, boolean textAlerts,
			boolean autoFromCrm, boolean autoFromOps, UUID autoProjectId, String autoProjectName, Integer defaultHourlyCents,
			boolean dailySummaryEmail, Integer dailySummaryHour, boolean aiTaskSummaries, boolean aiDeadlineWarnings,
			boolean canEdit) {
	}

	public record AlertView(UUID id, String kind, String title, String body, String link, boolean read, Instant createdAt) {
	}

	public record AlertsView(long unread, List<AlertView> items) {
	}

	/** Counts for Home and My work: the signed-in person's open tasks. */
	public record Summary(long open, long dueToday, long overdue, long dueThisWeek) {
	}

	/* ── Requests ───────────────────────────────────────────────────── */

	/** templateId: a saved template's id, or "builtin:&lt;key&gt;". Used only when creating. */
	public record ProjectRequest(String name, String description, UUID ownerUserId, String status, String priority, String color,
			UUID categoryId, UUID departmentId, UUID locationId, Long budgetCents, String visibility, LocalDate startDate,
			LocalDate endDate, String templateId) {
	}

	public record MemberRequest(UUID userId, String role) {
	}

	public record MilestoneRequest(String name, String description, LocalDate dueDate, Boolean done) {
	}

	/** parentId: makes this a subtask (only when creating). */
	public record TaskRequest(String title, String notes, UUID statusId, List<UUID> assigneeIds, List<UUID> watcherIds,
			UUID reporterUserId, LocalDate startDate, LocalDate dueDate, String priority, UUID categoryId, UUID departmentId,
			UUID locationId, List<UUID> labelIds, UUID milestoneId, UUID parentId, String linkType, UUID linkId, Boolean clinical,
			UUID queueId) {
	}

	public record MoveRequest(UUID statusId, Integer index) {
	}

	/**
	 * action: STATUS (statusId), ADD_ASSIGNEE / SET_ASSIGNEE (userId; SET with no userId clears), PRIORITY (priority),
	 * DATES (startDate, dueDate; null clears), ADD_LABEL / REMOVE_LABEL (labelId), MOVE (projectId), DELETE.
	 */
	public record BulkRequest(List<UUID> taskIds, String action, UUID statusId, UUID userId, String priority, LocalDate startDate,
			LocalDate dueDate, UUID labelId, UUID projectId) {
	}

	/** action: ARCHIVE, UNARCHIVE, STATUS (status), DELETE. */
	public record ProjectBulkRequest(List<UUID> projectIds, String action, String status) {
	}

	public record CheckRequest(String text, Boolean done, Boolean requiresSignOff, Boolean signOff) {
	}

	public record CommentRequest(String body) {
	}

	/** A web link (url) or a document vault file (vaultFileId). */
	public record LinkRequest(String name, String url, UUID vaultFileId) {
	}

	public record StatusItem(UUID id, String name, String tone, Boolean done) {
	}

	public record StatusesRequest(List<StatusItem> statuses) {
	}

	public record OptionItem(UUID id, String name, String tone) {
	}

	public record OptionsRequest(List<OptionItem> items) {
	}

	public record NewOptionRequest(String kind, String name, String tone) {
	}

	public record SaveTemplateRequest(String name, String description) {
	}

	public record SettingsRequest(String timezone, Boolean reminders, Integer dueSoonDays, Boolean emailAlerts, Boolean textAlerts,
			Boolean autoFromCrm, Boolean autoFromOps, UUID autoProjectId, Integer defaultHourlyCents,
			Boolean dailySummaryEmail, Integer dailySummaryHour, Boolean aiTaskSummaries, Boolean aiDeadlineWarnings) {
	}

	/* ── Phase 2: healthcare ops ────────────────────────────────────── */

	public record QueueView(UUID id, String name, String roleKey, String description, boolean active, int position,
			List<UUID> memberIds, long openTasks) {
	}

	public record QueueRequest(String name, String roleKey, String description, Boolean active, List<UUID> memberIds) {
	}

	public record SlaPolicyView(UUID id, String name, String matchPriority, Boolean matchClinical, int completeHours,
			int warnHoursBefore, UUID escalateQueueId, String escalateQueueName, String escalateRoleKey, boolean active,
			int position) {
	}

	public record SlaPolicyRequest(String name, String matchPriority, Boolean matchClinical, Integer completeHours,
			Integer warnHoursBefore, UUID escalateQueueId, String escalateRoleKey, Boolean active) {
	}

	public record RecurrenceView(UUID id, UUID projectId, String projectName, String title, String notes, String priority,
			boolean clinical, UUID queueId, String queueName, UUID statusId, UUID milestoneId, UUID categoryId, UUID departmentId,
			UUID locationId, UUID assigneeUserId, String assigneeName, String frequency, int intervalN, String byWeekday,
			LocalDate nextRunDate, LocalDate untilDate, boolean active, UUID lastTaskId) {
	}

	public record RecurrenceRequest(String title, String notes, String priority, Boolean clinical, UUID queueId, UUID statusId,
			UUID milestoneId, UUID categoryId, UUID departmentId, UUID locationId, UUID assigneeUserId, String frequency,
			Integer intervalN, String byWeekday, LocalDate nextRunDate, LocalDate untilDate, Boolean active) {
	}

	public record ChecklistTemplateItemView(UUID id, String text, boolean requiresSignOff, int position) {
	}

	public record ChecklistTemplateView(UUID id, String name, UUID locationId, boolean active, int position,
			List<ChecklistTemplateItemView> items) {
	}

	public record ChecklistTemplateItemRequest(String text, Boolean requiresSignOff) {
	}

	public record ChecklistTemplateRequest(String name, UUID locationId, Boolean active, List<ChecklistTemplateItemRequest> items) {
	}

	public record ChecklistRunItemView(UUID id, String text, boolean requiresSignOff, boolean done, UUID signedOffByUserId,
			String signedOffByName, Instant signedOffAt, int position) {
	}

	public record ChecklistRunView(UUID id, UUID templateId, String templateName, LocalDate runDate, String status,
			Instant completedAt, List<ChecklistRunItemView> items, int doneCount, int totalCount) {
	}

	public record ChecklistRunItemRequest(Boolean done, Boolean signOff) {
	}

	public record HandoverTaskView(UUID taskId, String taskTitle) {
	}

	public record HandoverView(UUID id, UUID fromUserId, String fromName, UUID toUserId, String toName, UUID toQueueId,
			String toQueueName, LocalDate shiftDate, String summary, int openTaskCount, String notes, Instant acknowledgedAt,
			String acknowledgedByName, Instant createdAt, List<HandoverTaskView> tasks, boolean canAcknowledge) {
	}

	public record HandoverRequest(UUID toUserId, UUID toQueueId, LocalDate shiftDate, String notes, List<UUID> taskIds) {
	}

	public record ComplianceItemView(UUID id, String title, String description, String cadence, LocalDate nextDue,
			UUID ownerUserId, String ownerName, UUID queueId, String queueName, UUID projectId, String projectName,
			boolean clinical, boolean active, UUID lastGeneratedTaskId) {
	}

	public record ComplianceItemRequest(String title, String description, String cadence, LocalDate nextDue, UUID ownerUserId,
			UUID queueId, UUID projectId, Boolean clinical, Boolean active) {
	}

	/* ── Phase 3: views and reports ─────────────────────────────────── */

	public record CalendarEvent(UUID taskId, UUID projectId, String projectName, String title, LocalDate dueDate, String priority,
			boolean done, boolean overdue, boolean clinical, List<Ref> assignees) {
	}

	public record TimelineTask(UUID id, UUID parentId, String title, LocalDate startDate, LocalDate dueDate, boolean done,
			String priority, boolean clinical, List<Ref> assignees, int progressPct) {
	}

	public record TimelineDep(UUID id, UUID predecessorId, UUID successorId, String kind) {
	}

	public record TimelineView(UUID projectId, String projectName, LocalDate startDate, LocalDate endDate, Long budgetCents,
			List<TimelineTask> tasks, List<TimelineDep> deps) {
	}

	public record DepRequest(UUID predecessorId, UUID successorId, String kind) {
	}

	public record WorkloadPerson(UUID userId, String name, long openTasks, long overdueTasks, long statTasks, int loggedMinutes,
			Long estimatedCents) {
	}

	public record WorkloadView(LocalDate from, LocalDate to, List<WorkloadPerson> people) {
	}

	public record SavedFilterView(UUID id, String name, String scope, UUID projectId, String queryJson, boolean shared,
			boolean mine, Instant createdAt) {
	}

	public record SavedFilterRequest(String name, String scope, UUID projectId, String queryJson, Boolean shared) {
	}

	public record TimeEntryView(UUID id, UUID projectId, String projectName, UUID taskId, String taskTitle, UUID userId,
			String userName, LocalDate workDate, int minutes, String note, boolean billable, Instant createdAt, boolean canEdit) {
	}

	public record TimeEntryRequest(UUID taskId, LocalDate workDate, Integer minutes, String note, Boolean billable) {
	}

	public record CustomFieldView(UUID id, String name, String fieldKey, String kind, String optionsJson, String appliesTo,
			boolean required, int position, boolean active) {
	}

	public record CustomFieldRequest(String name, String fieldKey, String kind, String optionsJson, String appliesTo,
			Boolean required, Boolean active) {
	}

	public record CustomValueView(UUID fieldId, String fieldKey, String name, String kind, String text, java.math.BigDecimal number,
			LocalDate date, Boolean bool) {
	}

	public record CustomValueRequest(UUID fieldId, String text, java.math.BigDecimal number, LocalDate date, Boolean bool) {
	}

	public record DashboardView(long projectsActive, long projectsOnHold, long openTasks, long overdueTasks, long statTasks,
			long dueThisWeek, int loggedMinutesThisWeek, Long budgetCentsTotal, Long loggedCostCents, List<ProjectRow> atRisk) {
	}

	public record ReportRow(String group, long openTasks, long doneTasks, long overdueTasks, int loggedMinutes, Long budgetCents) {
	}

	/* ── Phase 4: automation ────────────────────────────────────────── */

	public record AutomationRuleView(UUID id, String name, boolean active, String triggerType, String triggerJson,
			String actionType, String actionJson, boolean requireApproval, int position) {
	}

	public record AutomationRuleRequest(String name, Boolean active, String triggerType, String triggerJson,
			String actionType, String actionJson, Boolean requireApproval) {
	}

	public record ApprovalView(UUID id, UUID ruleId, String ruleName, UUID taskId, String taskTitle, UUID projectId,
			String projectName, String status, String payloadJson, String note, Instant createdAt, Instant decidedAt,
			String requestedByName, String decidedByName) {
	}

	public record ApprovalDecisionRequest(String note) {
	}

	public record ImportJobView(UUID id, String kind, String status, String filename, UUID projectId, String projectName,
			int rowCount, int successCount, int errorCount, Instant createdAt, Instant finishedAt, List<ImportLogView> logs) {
	}

	public record ImportLogView(Integer rowNumber, String level, String message) {
	}

	public record AiSummaryView(UUID entityId, String entityType, String kind, String summaryText, String riskLevel,
			String model, Instant updatedAt, boolean fromAi) {
	}
}
