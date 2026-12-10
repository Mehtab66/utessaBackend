package com.crm.crm_backend.projects.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** One CSV import run. */
@Getter
@Setter
@Entity
@Table(name = "pm_import_jobs")
public class PmImportJob extends PmEntity {

	@Column(nullable = false)
	private String kind = "TASKS";

	@Column(nullable = false)
	private String status = "PENDING";

	@Column
	private String filename;

	@Column(name = "project_id")
	private UUID projectId;

	@Column(name = "row_count", nullable = false)
	private int rowCount;

	@Column(name = "success_count", nullable = false)
	private int successCount;

	@Column(name = "error_count", nullable = false)
	private int errorCount;

	@Column(name = "created_by_user_id")
	private UUID createdByUserId;

	@Column(name = "started_at")
	private Instant startedAt;

	@Column(name = "finished_at")
	private Instant finishedAt;
}
