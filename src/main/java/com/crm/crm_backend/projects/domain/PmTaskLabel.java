package com.crm.crm_backend.projects.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A label on a task. */
@Getter
@Setter
@Entity
@Table(name = "pm_task_labels")
public class PmTaskLabel extends PmEntity {

	@Column(name = "task_id", nullable = false)
	private UUID taskId;

	@Column(name = "label_id", nullable = false)
	private UUID labelId;
}
