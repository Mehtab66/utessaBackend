package com.crm.crm_backend.projects.domain;

import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Entity
@Table(name = "pm_time_entries")
public class PmTimeEntry extends PmEntity {

	@Column(name = "project_id", nullable = false)
	private UUID projectId;

	@Column(name = "task_id", nullable = false)
	private UUID taskId;

	@Column(name = "user_id", nullable = false)
	private UUID userId;

	@Column(name = "work_date", nullable = false)
	private LocalDate workDate;

	@Column(nullable = false)
	private int minutes;

	@Column
	private String note;

	@Column(nullable = false)
	private boolean billable = true;
}
