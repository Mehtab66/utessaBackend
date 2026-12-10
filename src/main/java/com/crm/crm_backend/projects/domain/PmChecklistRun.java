package com.crm.crm_backend.projects.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** One day's instance of a daily checklist template. */
@Getter
@Setter
@Entity
@Table(name = "pm_checklist_runs")
public class PmChecklistRun extends PmEntity {

	@Column(name = "template_id", nullable = false)
	private UUID templateId;

	@Column(name = "run_date", nullable = false)
	private LocalDate runDate;

	/** OPEN or DONE */
	@Column(nullable = false)
	private String status = "OPEN";

	@Column(name = "completed_at")
	private Instant completedAt;
}
