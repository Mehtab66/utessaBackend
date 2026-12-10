package com.crm.crm_backend.projects.domain;

import java.time.Instant;
import java.util.UUID;

import org.hibernate.annotations.Immutable;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** One audit trail row. Rows are only ever added; the database refuses changes and deletes. */
@Getter
@Setter
@Entity
@Immutable
@Table(name = "pm_audit")
public class PmAudit {

	@Id
	private UUID id;

	@Column(name = "organization_id", nullable = false, updatable = false)
	private UUID organizationId;

	@Column(name = "user_id")
	private UUID userId;

	@Column(name = "user_name")
	private String userName;

	@Column(nullable = false)
	private String action;

	@Column(name = "project_id")
	private UUID projectId;

	@Column(name = "project_name")
	private String projectName;

	@Column(name = "task_id")
	private UUID taskId;

	@Column(name = "task_title")
	private String taskTitle;

	@Column(name = "patient_linked", nullable = false)
	private boolean patientLinked;

	private String details;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;
}
