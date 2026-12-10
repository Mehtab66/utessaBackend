package com.crm.crm_backend.projects.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A key date in a project that groups tasks. */
@Getter
@Setter
@Entity
@Table(name = "pm_milestones")
public class PmMilestone extends PmEntity {

	@Column(name = "project_id", nullable = false)
	private UUID projectId;

	@Column(nullable = false)
	private String name;

	@Column(columnDefinition = "TEXT")
	private String description;

	@Column(name = "due_date")
	private LocalDate dueDate;

	@Column(name = "done_at")
	private Instant doneAt;

	@Column(nullable = false)
	private int position;
}
