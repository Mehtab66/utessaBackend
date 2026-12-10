package com.crm.crm_backend.projects.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A row-level message from a CSV import. */
@Getter
@Setter
@Entity
@Table(name = "pm_import_logs")
public class PmImportLog extends PmEntity {

	@Column(name = "job_id", nullable = false)
	private UUID jobId;

	@Column(name = "row_number")
	private Integer rowNumber;

	@Column(nullable = false)
	private String level = "INFO";

	@Column(nullable = false)
	private String message;
}
