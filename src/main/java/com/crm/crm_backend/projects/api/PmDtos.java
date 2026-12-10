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
			boolean canEdit) {
	}

	public record ActivityView(UUID id, UUID taskId, String userName, String text, Instant createdAt) {
	}

	public record ProjectDetail(ProjectRow project, List<StatusView> statuses, List<TaskView> tasks, List<MilestoneView> milestones,
			List<MemberView> members, List<ActivityView> activity) {
	}

	public record CheckView(UUID id, String text, boolean done, int position) {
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

	public record SettingsView(String timezone, boolean reminders, int dueSoonDays, boolean emailAlerts, boolean canEdit) {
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
			UUID locationId, List<UUID> labelIds, UUID milestoneId, UUID parentId, String linkType, UUID linkId) {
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

	public record CheckRequest(String text, Boolean done) {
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

	public record SettingsRequest(String timezone, Boolean reminders, Integer dueSoonDays, Boolean emailAlerts) {
	}
}
