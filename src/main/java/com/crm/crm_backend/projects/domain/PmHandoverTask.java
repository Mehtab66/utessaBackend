package com.crm.crm_backend.projects.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Entity
@Table(name = "pm_handover_tasks")
public class PmHandoverTask extends PmEntity {

	@Column(name = "handover_id", nullable = false)
	private UUID handoverId;

	@Column(name = "task_id", nullable = false)
	private UUID taskId;

	@Column(name = "task_title", nullable = false)
	private String taskTitle;
}
