package com.crm.crm_backend.projects.domain;

import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** Recurring compliance obligation on the practice calendar. */
@Getter
@Setter
@Entity
@Table(name = "pm_compliance_items")
public class PmComplianceItem extends PmEntity {

	@Column(nullable = false)
	private String title;

	@Column(columnDefinition = "TEXT")
	private String description;

	/** ONCE, MONTHLY, QUARTERLY, YEARLY */
	@Column(nullable = false)
	private String cadence;

	@Column(name = "next_due", nullable = false)
	private LocalDate nextDue;

	@Column(name = "owner_user_id")
	private UUID ownerUserId;

	@Column(name = "queue_id")
	private UUID queueId;

	@Column(name = "project_id")
	private UUID projectId;

	@Column(nullable = false)
	private boolean clinical;

	@Column(nullable = false)
	private boolean active = true;

	@Column(name = "last_generated_task_id")
	private UUID lastGeneratedTaskId;
}
