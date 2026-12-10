package com.crm.crm_backend.projects.domain;

import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** Schedule that spawns tasks into a project on a cadence. */
@Getter
@Setter
@Entity
@Table(name = "pm_recurrences")
public class PmRecurrence extends PmEntity {

	@Column(name = "project_id", nullable = false)
	private UUID projectId;

	@Column(nullable = false)
	private String title;

	@Column(columnDefinition = "TEXT")
	private String notes;

	@Column(nullable = false)
	private String priority = "NORMAL";

	@Column(nullable = false)
	private boolean clinical;

	@Column(name = "queue_id")
	private UUID queueId;

	@Column(name = "status_id")
	private UUID statusId;

	@Column(name = "milestone_id")
	private UUID milestoneId;

	@Column(name = "category_id")
	private UUID categoryId;

	@Column(name = "department_id")
	private UUID departmentId;

	@Column(name = "location_id")
	private UUID locationId;

	@Column(name = "assignee_user_id")
	private UUID assigneeUserId;

	/** DAILY, WEEKLY, MONTHLY */
	@Column(nullable = false)
	private String frequency;

	@Column(name = "interval_n", nullable = false)
	private int intervalN = 1;

	/** Comma-separated ISO weekdays 1–7 for WEEKLY (1=Mon). */
	@Column(name = "by_weekday")
	private String byWeekday;

	@Column(name = "next_run_date", nullable = false)
	private LocalDate nextRunDate;

	@Column(name = "until_date")
	private LocalDate untilDate;

	@Column(nullable = false)
	private boolean active = true;

	@Column(name = "last_task_id")
	private UUID lastTaskId;
}
