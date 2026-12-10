package com.crm.crm_backend.projects.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import org.hibernate.annotations.SQLRestriction;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A task (or a subtask, when parentId is set) in a project. Tasks in the trash are hidden from every query. */
@Getter
@Setter
@Entity
@Table(name = "pm_tasks")
@SQLRestriction("deleted_at is null")
public class PmTask extends PmEntity {

	@Column(name = "project_id", nullable = false)
	private UUID projectId;

	@Column(name = "parent_id")
	private UUID parentId;

	@Column(name = "milestone_id")
	private UUID milestoneId;

	@Column(nullable = false)
	private String title;

	@Column(columnDefinition = "TEXT")
	private String notes;

	@Column(name = "status_id", nullable = false)
	private UUID statusId;

	@Column(name = "reporter_user_id")
	private UUID reporterUserId;

	@Column(name = "start_date")
	private LocalDate startDate;

	@Column(name = "due_date")
	private LocalDate dueDate;

	/** LOW, NORMAL, HIGH, URGENT, STAT */
	@Column(nullable = false)
	private String priority = "NORMAL";

	@Column(name = "category_id")
	private UUID categoryId;

	@Column(name = "department_id")
	private UUID departmentId;

	@Column(name = "location_id")
	private UUID locationId;

	/** Clinical work: alerts never include patient labels. */
	@Column(nullable = false)
	private boolean clinical;

	@Column(name = "queue_id")
	private UUID queueId;

	@Column(name = "sla_policy_id")
	private UUID slaPolicyId;

	@Column(name = "sla_due_at")
	private Instant slaDueAt;

	@Column(name = "sla_breached_at")
	private Instant slaBreachedAt;

	@Column(name = "escalated_at")
	private Instant escalatedAt;

	@Column(name = "recurrence_id")
	private UUID recurrenceId;

	/** Idempotency key for auto-created tasks (crm-task:…, ops-compliance:…). */
	@Column(name = "source_key")
	private String sourceKey;

	@Column(nullable = false)
	private int position;

	/** Set while the task sits in a "done" status. */
	@Column(name = "completed_at")
	private Instant completedAt;

	/** PATIENT (CRM) or PROVIDER (Operations); shown only while that module is on. */
	@Column(name = "link_type")
	private String linkType;

	@Column(name = "link_id")
	private UUID linkId;

	@Column(name = "link_label")
	private String linkLabel;

	@Column(name = "created_by_user_id")
	private UUID createdByUserId;

	@Column(name = "deleted_at")
	private Instant deletedAt;

	@Column(name = "deleted_by_user_id")
	private UUID deletedByUserId;

	@Column(name = "deleted_with_parent", nullable = false)
	private boolean deletedWithParent;

	public boolean isPatientLinked() {
		return "PATIENT".equals(linkType);
	}
}
