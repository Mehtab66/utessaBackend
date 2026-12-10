package com.crm.crm_backend.projects.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** One checklist line inside a task. */
@Getter
@Setter
@Entity
@Table(name = "pm_task_checks")
public class PmCheck extends PmEntity {

	@Column(name = "task_id", nullable = false)
	private UUID taskId;

	@Column(nullable = false)
	private String text;

	@Column(nullable = false)
	private boolean done;

	@Column(nullable = false)
	private int position;
}
