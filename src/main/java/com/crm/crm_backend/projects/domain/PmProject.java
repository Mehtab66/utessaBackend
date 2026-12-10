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

/** A project: tasks, people, milestones, dates and a budget. Projects in the trash are hidden from every query. */
@Getter
@Setter
@Entity
@Table(name = "pm_projects")
@SQLRestriction("deleted_at is null")
public class PmProject extends PmEntity {

	@Column(nullable = false)
	private String name;

	@Column(columnDefinition = "TEXT")
	private String description;

	@Column(name = "owner_user_id")
	private UUID ownerUserId;

	/** PLANNED, ACTIVE, ON_HOLD, COMPLETED, ARCHIVED */
	@Column(nullable = false)
	private String status = "ACTIVE";

	@Column(name = "start_date")
	private LocalDate startDate;

	@Column(name = "end_date")
	private LocalDate endDate;

	/** LOW, NORMAL, HIGH, URGENT */
	@Column(nullable = false)
	private String priority = "NORMAL";

	@Column(nullable = false)
	private String color = "blue";

	@Column(name = "category_id")
	private UUID categoryId;

	@Column(name = "department_id")
	private UUID departmentId;

	@Column(name = "location_id")
	private UUID locationId;

	@Column(name = "budget_cents")
	private Long budgetCents;

	/** OPEN (everyone with Projects) or PRIVATE (members only) */
	@Column(nullable = false)
	private String visibility = "OPEN";

	@Column(name = "archived_at")
	private Instant archivedAt;

	@Column(name = "deleted_at")
	private Instant deletedAt;

	@Column(name = "deleted_by_user_id")
	private UUID deletedByUserId;

	@Column(name = "created_by_user_id")
	private UUID createdByUserId;

	public boolean isPrivate() {
		return "PRIVATE".equals(visibility);
	}

	public boolean isArchived() {
		return "ARCHIVED".equals(status);
	}
}
